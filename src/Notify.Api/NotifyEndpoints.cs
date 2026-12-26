using System.Globalization;
using System.Security.Claims;
using System.Text.Json;
using GoreeCloud.Notify.Postgres;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Net.Http.Headers;

namespace GoreeCloud.Notify.Api;

public enum StreamOperation { Publish, Replay, ManageConsent, DeleteEvents, UseDevices }
public sealed record StreamBinding(Guid Tenant, Guid Recipient, ScopedStore Store)
{
    /// <summary>Released when the whole response has ended, including a stream.</summary>
    internal IDisposable? Lease { get; init; }
    /// <summary>Cancelled when the grant is removed or changed.</summary>
    internal CancellationToken Ended { get; init; }
}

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
        var group = endpoints.MapGroup("/v1");
        group.RequireAuthorization(Policy);
        group.RequireAuthorization(new AuthorizationPolicyBuilder().RequireAuthenticatedUser().Build());
        group.MapPost("/notifications", Publish);
        group.MapGet("/notifications", Replay);
        group.MapPost("/notifications/delete", Delete);
        group.MapGet("/delivery-consents", ListConsent);
        group.MapPut("/delivery-consents", SetConsent);
        group.MapGet("/quiet-hours", GetQuietHours);
        group.MapPut("/quiet-hours", SetQuietHours);
        return group;
    }

    internal static IResult Error(int status, string error) => Results.Json(new { error }, statusCode: status);

    internal static async Task<IResult> WithBinding(HttpContext context, IStreamAuthorizer authorizer,
        StreamOperation operation, Func<StreamBinding, CancellationToken, Task<IResult>> action,
        string conflict = "idempotency_conflict", string notFound = "consent_source_unavailable")
    {
        context.Response.Headers.CacheControl = "no-store";
        if (!context.User.Identities.Any(i => i.IsAuthenticated))
            return Error(401, "unauthorized");
        // Before the authorizer, so no host can forget it.
        if (!NotifyPermissions.Allows(context.User, operation))
        {
            context.Response.Headers.WWWAuthenticate = $"Bearer error=\"insufficient_scope\", scope=\"{NotifyPermissions.Required(operation).Scope}\"";
            return Error(403, "insufficient_scope");
        }
        using var turn = (context.RequestServices.GetService<NotifyLimits>() ?? NotifyLimits.Default).Enter(context.User, operation);
        if (turn.Refused != 0)
        {
            context.Response.Headers.RetryAfter = turn.RetryAfterSeconds.ToString(CultureInfo.InvariantCulture);
            return Error(turn.Refused, turn.Refused == 429 ? "rate_limited" : "unavailable");
        }
        using var budget = CancellationTokenSource.CreateLinkedTokenSource(context.RequestAborted);
        budget.CancelAfter(TimeSpan.FromSeconds(15));
        try
        {
            var binding = await authorizer.AuthorizeAsync(context.User, operation, budget.Token);
            if (binding?.Lease is { } lease) context.Response.RegisterForDispose(lease);
            if (binding is null || binding.Tenant == Guid.Empty || binding.Recipient == Guid.Empty)
                return Error(403, "forbidden");
            return await action(binding, budget.Token);
        }
        catch (StoreException ex)
        {
            if (ex.Failure == StoreFailure.Limited) context.Response.Headers.RetryAfter = "600";
            return ex.Failure switch
            {
                StoreFailure.Denied => Error(403, "forbidden"),
                StoreFailure.Invalid => Error(400, "invalid_request"),
                StoreFailure.Conflict => Error(409, conflict),
                StoreFailure.Unavailable => Error(503, "unavailable"),
                StoreFailure.NotFound => Error(404, notFound),
                StoreFailure.Limited => Error(429, "rate_limited"),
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

    /// <summary>Bounded strict JSON body shared by all write endpoints. Exactly one value is null.</summary>
    internal static async Task<(JsonDocument? Document, IResult? Error)> ReadBody(HttpRequest request, CancellationToken ct)
    {
        if (!MediaTypeHeaderValue.TryParse(request.ContentType, out var media) ||
            !string.Equals(media.MediaType.Value, "application/json", StringComparison.OrdinalIgnoreCase) ||
            (media.Charset.HasValue && !string.Equals(media.Charset.Value?.Trim('"'), "utf-8", StringComparison.OrdinalIgnoreCase)) ||
            request.Headers.ContainsKey("Content-Encoding"))
            return (null, Error(415, "unsupported_media_type"));
        if (request.ContentLength > MaxBodyBytes) return (null, Error(413, "body_too_large"));
        // Bounded even for chunked requests or absent Content-Length.
        var bytes = new byte[MaxBodyBytes + 1];
        int used = 0;
        while (used < bytes.Length)
        {
            int n = await request.Body.ReadAsync(bytes.AsMemory(used), ct);
            if (n == 0) break;
            used += n;
        }
        if (used > MaxBodyBytes) return (null, Error(413, "body_too_large"));
        return (JsonDocument.Parse(bytes.AsMemory(0, used), JsonOptions), null);
    }

    private static Task<IResult> Publish(HttpContext context, IStreamAuthorizer authorizer)
        => WithBinding(context, authorizer, StreamOperation.Publish, async (binding, ct) =>
        {
            var request = context.Request;
            if (request.Query.Count != 0) return Error(400, "invalid_request");
            if (!request.Headers.TryGetValue("Idempotency-Key", out var keys) || keys.Count != 1 ||
                string.IsNullOrEmpty(keys[0]) || keys[0]!.Length > 128)
                return Error(400, "invalid_request");
            var (document, error) = await ReadBody(request, ct);
            if (document is null) return error!;
            using var owned = document;
            var root = document.RootElement;
            if (root.ValueKind != JsonValueKind.Object || root.EnumerateObject().Count() != 2 ||
                !root.TryGetProperty("topic", out var topic) || topic.ValueKind != JsonValueKind.String ||
                !root.TryGetProperty("payload", out var payload) || payload.ValueKind != JsonValueKind.Object)
                return Error(400, "invalid_request");

            var result = await binding.Store.PublishAsync(binding.Tenant, binding.Recipient,
                keys[0]!, Text(topic), payload, ct);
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
            if (!Limit(request, ref limit)) return Error(400, "invalid_request");

            var events = await binding.Store.ReplayAsync(binding.Tenant, binding.Recipient, after, limit, ct);
            return Results.Json(new
            {
                events = events.Select(e => new { eventId = e.EventId, sequence = e.Sequence,
                    topic = e.Topic, payload = e.Payload, createdUtc = e.CreatedUtc,
                    publisher = new { id = e.Publisher, name = e.PublisherName } }),
                nextCursor = events.Count == 0 ? after : events[^1].Sequence
            });
        });

    private static Task<IResult> Delete(HttpContext context, IStreamAuthorizer authorizer)
        => WithBinding(context, authorizer, StreamOperation.DeleteEvents, async (binding, ct) =>
        {
            if (context.Request.Query.Count != 0) return Error(400, "invalid_request");
            var (document, error) = await ReadBody(context.Request, ct);
            if (document is null) return error!;
            using var owned = document;
            var root = document.RootElement;
            if (root.ValueKind != JsonValueKind.Object || root.EnumerateObject().Count() != 1 ||
                !root.TryGetProperty("eventIds", out var list) || list.ValueKind != JsonValueKind.Array ||
                list.GetArrayLength() is < 1 or > 100)
                return Error(400, "invalid_request");
            var ids = new List<Guid>(list.GetArrayLength());
            foreach (var item in list.EnumerateArray())
            {
                if (item.ValueKind != JsonValueKind.String || !Guid.TryParseExact(Text(item), "D", out var id))
                    return Error(400, "invalid_request");
                ids.Add(id);
            }
            return Results.Json(new { deleted = await binding.Store.DeleteEventsAsync(binding.Tenant, binding.Recipient, ids, ct) });
        });

    private static Task<IResult> ListConsent(HttpContext context, IStreamAuthorizer authorizer)
        => WithBinding(context, authorizer, StreamOperation.ManageConsent, async (binding, ct) =>
        {
            var request = context.Request;
            if (request.ContentLength > 0 || request.Headers.ContainsKey("Transfer-Encoding") ||
                request.Query.Keys.Any(k => k is not ("afterPublisher" or "afterTopic" or "limit")))
                return Error(400, "invalid_request");
            int limit = 20;
            Guid? publisher = null;
            string? topic = null;
            if (!Limit(request, ref limit)) return Error(400, "invalid_request");
            if (request.Query.TryGetValue("afterPublisher", out var id))
            {
                if (id.Count != 1 || !Guid.TryParseExact(id[0], "D", out var parsed)) return Error(400, "invalid_request");
                publisher = parsed;
            }
            if (request.Query.TryGetValue("afterTopic", out var name))
            {
                if (name.Count != 1 || string.IsNullOrEmpty(name[0])) return Error(400, "invalid_request");
                topic = name[0];
            }
            // The adapter rejects a cursor with only one half.
            var sources = await binding.Store.ListConsentAsync(binding.Tenant, binding.Recipient, publisher, topic, limit, ct);
            return Results.Json(new
            {
                consents = sources.Select(s => new { publisher = new { id = s.Publisher, name = s.PublisherName },
                    topic = s.Topic, enabled = s.Enabled, allowSinceUtc = s.AllowSinceUtc, canEnable = s.CanEnable,
                    duringQuietHours = s.DuringQuietHours }),
                nextCursor = sources.Count < limit ? null : new { afterPublisher = sources[^1].Publisher, afterTopic = sources[^1].Topic }
            });
        });

    private static Task<IResult> SetConsent(HttpContext context, IStreamAuthorizer authorizer)
        => WithBinding(context, authorizer, StreamOperation.ManageConsent, async (binding, ct) =>
        {
            if (context.Request.Query.Count != 0) return Error(400, "invalid_request");
            var (document, error) = await ReadBody(context.Request, ct);
            if (document is null) return error!;
            using var owned = document;
            var root = document.RootElement;
            JsonElement quiet = default;
            bool choice = root.ValueKind == JsonValueKind.Object && root.TryGetProperty("duringQuietHours", out quiet);
            if (root.ValueKind != JsonValueKind.Object || root.EnumerateObject().Count() != (choice ? 4 : 3) ||
                (choice && quiet.ValueKind is not (JsonValueKind.True or JsonValueKind.False)) ||
                !root.TryGetProperty("publisher", out var publisher) || publisher.ValueKind != JsonValueKind.String ||
                !Guid.TryParseExact(Text(publisher), "D", out var id) ||
                !root.TryGetProperty("topic", out var topic) || topic.ValueKind != JsonValueKind.String ||
                !root.TryGetProperty("enabled", out var enabled) || enabled.ValueKind is not (JsonValueKind.True or JsonValueKind.False))
                return Error(400, "invalid_request");
            var change = await binding.Store.SetConsentAsync(binding.Tenant, binding.Recipient, id,
                Text(topic), enabled.GetBoolean(), choice ? quiet.GetBoolean() : null, ct);
            return Results.Json(new { publisher = new { id, name = change.PublisherName }, topic = Text(topic),
                enabled = change.Enabled, allowSinceUtc = change.AllowSinceUtc, changed = change.Changed,
                duringQuietHours = change.DuringQuietHours });
        });

    private static IResult Quiet(QuietHours? hours, bool quietNow) => Results.Json(new
    {
        enabled = hours is not null,
        start = hours?.Start.ToString(ClockTime, CultureInfo.InvariantCulture),
        end = hours?.End.ToString(ClockTime, CultureInfo.InvariantCulture),
        timeZone = hours?.TimeZone,
        quietNow
    });

    private const string ClockTime = "HH:mm";

    private static Task<IResult> GetQuietHours(HttpContext context, IStreamAuthorizer authorizer)
        => WithBinding(context, authorizer, StreamOperation.ManageConsent, async (binding, ct) =>
        {
            var request = context.Request;
            if (request.ContentLength > 0 || request.Headers.ContainsKey("Transfer-Encoding") || request.Query.Count != 0)
                return Error(400, "invalid_request");
            var found = await binding.Store.GetQuietHoursAsync(binding.Tenant, binding.Recipient, ct);
            return Quiet(found?.Hours, found?.QuietNow ?? false);
        });

    // Turning quiet hours off takes nothing but the flag, because the stored times are deleted.
    private static Task<IResult> SetQuietHours(HttpContext context, IStreamAuthorizer authorizer)
        => WithBinding(context, authorizer, StreamOperation.ManageConsent, async (binding, ct) =>
        {
            if (context.Request.Query.Count != 0) return Error(400, "invalid_request");
            var (document, error) = await ReadBody(context.Request, ct);
            if (document is null) return error!;
            using var owned = document;
            var root = document.RootElement;
            if (root.ValueKind != JsonValueKind.Object || !root.TryGetProperty("enabled", out var enabled) ||
                enabled.ValueKind is not (JsonValueKind.True or JsonValueKind.False) ||
                root.EnumerateObject().Count() != (enabled.GetBoolean() ? 4 : 1))
                return Error(400, "invalid_request");
            if (!enabled.GetBoolean())
            {
                await binding.Store.ClearQuietHoursAsync(binding.Tenant, binding.Recipient, ct);
                return Quiet(null, false);
            }
            if (!Time(root, "start", out var start) || !Time(root, "end", out var end) ||
                !root.TryGetProperty("timeZone", out var zone) || zone.ValueKind != JsonValueKind.String)
                return Error(400, "invalid_request");
            var hours = new QuietHours(start, end, Text(zone));
            return Quiet(hours, await binding.Store.SetQuietHoursAsync(binding.Tenant, binding.Recipient, hours, ct));
        });

    private static bool Time(JsonElement root, string name, out TimeOnly time)
    {
        time = default;
        return root.TryGetProperty(name, out var value) && value.ValueKind == JsonValueKind.String &&
            TimeOnly.TryParseExact(Text(value), ClockTime, CultureInfo.InvariantCulture, DateTimeStyles.None, out time);
    }

    /// <summary>Escapes that are not valid text (such as a lone surrogate) are caller errors.</summary>
    internal static string Text(JsonElement value)
    {
        try { return value.GetString()!; }
        catch (InvalidOperationException) { throw new JsonException(); }
    }

    private static bool Limit(HttpRequest request, ref int limit) => !request.Query.TryGetValue("limit", out var page) ||
        (page.Count == 1 && Digits(page[0]) &&
         int.TryParse(page[0], NumberStyles.None, CultureInfo.InvariantCulture, out limit) && limit is >= 1 and <= 100);

    private static bool Digits(string? value) => value is { Length: > 0 and <= 19 } &&
        value.All(char.IsAsciiDigit);
}
