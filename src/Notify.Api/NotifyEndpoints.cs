using System.Globalization;
using System.Security.Claims;
using System.Text.Json;
using GoreeCloud.Notify.Postgres;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Microsoft.Net.Http.Headers;

namespace GoreeCloud.Notify.Api;

public enum StreamOperation { Publish, Replay }
public sealed record StreamBinding(Guid Tenant, Guid Recipient, ScopedStore Store);

/// <summary>Trusted host boundary. Bind verified issuer/subject and operation to one scoped
/// store and stream. Never derive this binding from request fields, unvalidated tokens,
/// email addresses, network location or shared untrusted login pools.</summary>
public interface IStreamAuthorizer
{
    ValueTask<StreamBinding?> AuthorizeAsync(ClaimsPrincipal principal, StreamOperation operation,
        CancellationToken cancellationToken);
}

/// <summary>Endpoint module only. No executable host or default authentication scheme.</summary>
public static class NotifyEndpoints
{
    public const string Policy = "Notify.AuthenticatedAccessToken";
    private const int MaxBodyBytes = 20 * 1024;
    private static readonly JsonDocumentOptions JsonOptions = new()
    {
        MaxDepth = 33, AllowDuplicateProperties = false
    };

    /// <summary>Host must register a verified bearer-access-token-only policy with this name,
    /// a trusted authorizer and security middleware. Missing policy fails closed.</summary>
    public static RouteGroupBuilder MapNotifyV1(this IEndpointRouteBuilder endpoints)
    {
        var group = endpoints.MapGroup("/v1/notifications");
        group.RequireAuthorization(Policy);
        group.RequireAuthorization(new AuthorizationPolicyBuilder().RequireAuthenticatedUser().Build());
        group.MapPost("", Publish);
        group.MapGet("", Replay);
        return group;
    }

    private static IResult Error(int status, string error) => Results.Json(new { error }, statusCode: status);

    private static async Task<IResult> WithBinding(HttpContext context, IStreamAuthorizer authorizer,
        StreamOperation operation, Func<StreamBinding, CancellationToken, Task<IResult>> action)
    {
        context.Response.Headers.CacheControl = "no-store";
        if (!context.User.Identities.Any(i => i.IsAuthenticated))
            return Error(401, "unauthorized");
        using var budget = CancellationTokenSource.CreateLinkedTokenSource(context.RequestAborted);
        budget.CancelAfter(TimeSpan.FromSeconds(15));
        try
        {
            var binding = await authorizer.AuthorizeAsync(context.User, operation, budget.Token);
            if (binding is null || binding.Tenant == Guid.Empty || binding.Recipient == Guid.Empty)
                return Error(403, "forbidden");
            return await action(binding, budget.Token);
        }
        catch (StoreException ex)
        {
            return ex.Failure switch
            {
                StoreFailure.Denied => Error(403, "forbidden"),
                StoreFailure.Invalid => Error(400, "invalid_request"),
                StoreFailure.Conflict => Error(409, "idempotency_conflict"),
                StoreFailure.Unavailable => Error(503, "unavailable"),
                _ => Error(500, "internal_error")
            };
        }
        catch (OperationCanceledException) when (context.RequestAborted.IsCancellationRequested) { throw; }
        catch (OperationCanceledException) when (budget.IsCancellationRequested)
        { return Error(503, "unavailable"); }
        catch (BadHttpRequestException ex) when (ex.StatusCode == 413)
        { return Error(413, "body_too_large"); }
        catch (JsonException) { return Error(400, "invalid_request"); }
        // No provider messages, request bodies, credentials or stack traces in HTTP responses.
        catch (Exception) { return Error(500, "internal_error"); }
    }

    private static Task<IResult> Publish(HttpContext context, IStreamAuthorizer authorizer)
        => WithBinding(context, authorizer, StreamOperation.Publish, async (binding, ct) =>
        {
            var request = context.Request;
            if (request.Query.Count != 0) return Error(400, "invalid_request");
            if (!MediaTypeHeaderValue.TryParse(request.ContentType, out var media) ||
                !string.Equals(media.MediaType.Value, "application/json", StringComparison.OrdinalIgnoreCase) ||
                (media.Charset.HasValue && !string.Equals(media.Charset.Value?.Trim('"'), "utf-8", StringComparison.OrdinalIgnoreCase)) ||
                request.Headers.ContainsKey("Content-Encoding"))
                return Error(415, "unsupported_media_type");
            if (request.ContentLength > MaxBodyBytes) return Error(413, "body_too_large");
            if (!request.Headers.TryGetValue("Idempotency-Key", out var keys) || keys.Count != 1 ||
                string.IsNullOrEmpty(keys[0]) || keys[0]!.Length > 128)
                return Error(400, "invalid_request");

            // Bounded even for chunked requests or absent Content-Length.
            var bytes = new byte[MaxBodyBytes + 1];
            int used = 0;
            while (used < bytes.Length)
            {
                int n = await request.Body.ReadAsync(bytes.AsMemory(used), ct);
                if (n == 0) break;
                used += n;
            }
            if (used > MaxBodyBytes) return Error(413, "body_too_large");
            using var document = JsonDocument.Parse(bytes.AsMemory(0, used), JsonOptions);
            var root = document.RootElement;
            if (root.ValueKind != JsonValueKind.Object || root.EnumerateObject().Count() != 2 ||
                !root.TryGetProperty("topic", out var topic) || topic.ValueKind != JsonValueKind.String ||
                !root.TryGetProperty("payload", out var payload) || payload.ValueKind != JsonValueKind.Object)
                return Error(400, "invalid_request");

            var result = await binding.Store.PublishAsync(binding.Tenant, binding.Recipient,
                keys[0]!, topic.GetString()!, payload, ct);
            return Results.Json(new { eventId = result.EventId, sequence = result.Sequence, created = result.Created },
                statusCode: result.Created ? 201 : 200);
        });

    private static Task<IResult> Replay(HttpContext context, IStreamAuthorizer authorizer)
        => WithBinding(context, authorizer, StreamOperation.Replay, async (binding, ct) =>
        {
            var request = context.Request;
            if (request.ContentLength > 0 || request.Headers.ContainsKey("Transfer-Encoding"))
                return Error(400, "invalid_request");
            if (request.Query.Keys.Any(k => k is not ("after" or "limit")))
                return Error(400, "invalid_request");
            long after = 0;
            int limit = 20;
            if (request.Query.TryGetValue("after", out var cursor) &&
                (cursor.Count != 1 || !Digits(cursor[0]) ||
                 !long.TryParse(cursor[0], NumberStyles.None, CultureInfo.InvariantCulture, out after)))
                return Error(400, "invalid_request");
            if (request.Query.TryGetValue("limit", out var page) &&
                (page.Count != 1 || !Digits(page[0]) ||
                 !int.TryParse(page[0], NumberStyles.None, CultureInfo.InvariantCulture, out limit) || limit is < 1 or > 100))
                return Error(400, "invalid_request");

            var events = await binding.Store.ReplayAsync(binding.Tenant, binding.Recipient, after, limit, ct);
            return Results.Json(new
            {
                events = events.Select(e => new { eventId = e.EventId, sequence = e.Sequence,
                    topic = e.Topic, payload = e.Payload, createdUtc = e.CreatedUtc }),
                nextCursor = events.Count == 0 ? after : events[^1].Sequence
            });
        });

    private static bool Digits(string? value) => value is { Length: > 0 and <= 19 } &&
        value.All(char.IsAsciiDigit);
}
