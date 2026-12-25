using System.Diagnostics;
using System.Text.Json;
using GoreeCloud.Notify.Delivery;
using GoreeCloud.Notify.Postgres;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Http.Features;
using Microsoft.AspNetCore.Routing;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;

namespace GoreeCloud.Notify.Api;

public sealed record DeviceStreamOptions
{
    /// <summary>How often to check that the device may still receive, and to show that the
    /// connection is alive.</summary>
    public TimeSpan Heartbeat { get; init; } = TimeSpan.FromSeconds(25);
    /// <summary>The device reconnects after this, with a fresh access token. A token that expires
    /// earlier ends the connection earlier.</summary>
    public TimeSpan MaxDuration { get; init; } = TimeSpan.FromMinutes(30);
    /// <summary>A device that does not take data for this long is disconnected.</summary>
    public TimeSpan WriteTimeout { get; init; } = TimeSpan.FromSeconds(10);
}

/// <summary>Device registration, event stream and confirmation. Endpoint module only.</summary>
public static class DeviceEndpoints
{
    /// <summary>Same host duties as MapNotifyV1. The host also registers one DeviceHub, which it
    /// shares with its DeliveryWorker.</summary>
    public static RouteGroupBuilder MapNotifyDevicesV1(this IEndpointRouteBuilder endpoints, DeviceStreamOptions? options = null)
    {
        options ??= new DeviceStreamOptions();
        if (options.Heartbeat < TimeSpan.FromMilliseconds(100) || options.Heartbeat > TimeSpan.FromMinutes(5)
            || options.WriteTimeout < TimeSpan.FromMilliseconds(100) || options.WriteTimeout > TimeSpan.FromMinutes(1)
            || options.MaxDuration < TimeSpan.FromSeconds(1) || options.MaxDuration > TimeSpan.FromDays(1))
            throw new ArgumentException("Device stream options are out of range.", nameof(options));
        var hub = endpoints.ServiceProvider.GetRequiredService<DeviceHub>();
        var group = endpoints.MapGroup("/v1/devices");
        group.RequireAuthorization(NotifyEndpoints.Policy);
        group.RequireAuthorization(new AuthorizationPolicyBuilder().RequireAuthenticatedUser().Build());

        group.MapGet("", (HttpContext context, IStreamAuthorizer authorizer) => Run(context, authorizer, async (binding, ct) =>
        {
            if (!NoInput(context.Request)) return Invalid();
            var devices = await binding.Store.ListDevicesAsync(binding.Tenant, binding.Recipient, ct);
            return Results.Json(new
            {
                devices = devices.Select(d => new { id = d.Device, name = d.Name, registeredUtc = d.RegisteredUtc,
                    lastSeenUtc = d.LastSeenUtc, connected = hub.IsConnected(binding.Tenant, binding.Recipient, d.Device) })
            });
        }));

        group.MapPut("/{device}", (string device, HttpContext context, IStreamAuthorizer authorizer) => Run(context, authorizer, async (binding, ct) =>
        {
            if (!Id(device, out var id) || context.Request.Query.Count != 0) return Invalid();
            var (document, error) = await NotifyEndpoints.ReadBody(context.Request, ct);
            if (document is null) return error!;
            using var owned = document;
            var root = document.RootElement;
            if (root.ValueKind != JsonValueKind.Object || root.EnumerateObject().Count() != 1 ||
                !root.TryGetProperty("name", out var name) || name.ValueKind != JsonValueKind.String) return Invalid();
            string text = NotifyEndpoints.Text(name);
            var result = await binding.Store.RegisterDeviceAsync(binding.Tenant, binding.Recipient, id, text, ct);
            return Results.Json(new { id, name = text, registeredUtc = result.RegisteredUtc, created = result.Created },
                statusCode: result.Created ? 201 : 200);
        }));

        group.MapDelete("/{device}", (string device, HttpContext context, IStreamAuthorizer authorizer) => Run(context, authorizer, async (binding, ct) =>
        {
            if (!Id(device, out var id) || !NoInput(context.Request)) return Invalid();
            bool removed = await binding.Store.RevokeDeviceAsync(binding.Tenant, binding.Recipient, id, ct);
            // Also after a repeated request, in case the first one stopped before this line.
            hub.Disconnect(binding.Tenant, binding.Recipient, id);
            return Results.Json(new { id, removed });
        }));

        group.MapPost("/{device}/confirmations", (string device, HttpContext context, IStreamAuthorizer authorizer) => Run(context, authorizer, async (binding, ct) =>
        {
            if (!Id(device, out var id) || context.Request.Query.Count != 0) return Invalid();
            var (document, error) = await NotifyEndpoints.ReadBody(context.Request, ct);
            if (document is null) return error!;
            using var owned = document;
            var root = document.RootElement;
            if (root.ValueKind != JsonValueKind.Object || root.EnumerateObject().Count() != 2 ||
                !root.TryGetProperty("eventId", out var eventId) || eventId.ValueKind != JsonValueKind.String ||
                !Id(NotifyEndpoints.Text(eventId), out var confirmed) ||
                !root.TryGetProperty("generation", out var generation) || generation.ValueKind != JsonValueKind.Number ||
                !generation.TryGetInt64(out long number) || number <= 0) return Invalid();
            return Results.Json(new { confirmed = hub.Confirm(binding.Tenant, binding.Recipient, id, confirmed, number) });
        }));

        // To all of the person's own devices. The words are fixed in the database, so there is nothing to send along.
        group.MapPost("/test-alert", (HttpContext context, IStreamAuthorizer authorizer) => Run(context, authorizer, async (binding, ct) =>
        {
            if (!NoInput(context.Request)) return Invalid();
            var sent = await binding.Store.SendTestAlertAsync(binding.Tenant, binding.Recipient, ct);
            return Results.Json(new { eventId = sent.EventId, sequence = sent.Sequence, createdUtc = sent.CreatedUtc, created = sent.Created },
                statusCode: sent.Created ? 201 : 200);
        }, "test_alert_unavailable"));

        group.MapGet("/{device}/stream", (string device, HttpContext context, IStreamAuthorizer authorizer) => Run(context, authorizer, async (binding, ct) =>
        {
            if (!Id(device, out var id) || !NoInput(context.Request)) return Invalid();
            var expires = context.Features.Get<IAuthenticateResultFeature>()?.AuthenticateResult?.Properties?.ExpiresUtc;
            var lifetime = options.MaxDuration;
            if (expires - DateTimeOffset.UtcNow is { } left && left < lifetime) lifetime = left;
            if (lifetime <= TimeSpan.Zero) return NotifyEndpoints.Error(401, "unauthorized");
            if (!await binding.Store.DeviceSeenAsync(binding.Tenant, binding.Recipient, id, ct)) return Unavailable();
            return new DeviceStream(binding, id, hub, options, lifetime);
        }));
        return group;
    }

    private static Task<IResult> Run(HttpContext context, IStreamAuthorizer authorizer, Func<StreamBinding, CancellationToken, Task<IResult>> action,
        string notFound = "device_unavailable")
        => NotifyEndpoints.WithBinding(context, authorizer, StreamOperation.UseDevices, action, "device_limit", notFound);
    private static IResult Invalid() => NotifyEndpoints.Error(400, "invalid_request");
    private static IResult Unavailable() => NotifyEndpoints.Error(404, "device_unavailable");
    private static bool Id(string? value, out Guid id) => Guid.TryParseExact(value, "D", out id) && id != Guid.Empty;
    private static bool NoInput(HttpRequest request) => request.Query.Count == 0 && !(request.ContentLength > 0) &&
        !request.Headers.ContainsKey("Transfer-Encoding");

    /// <summary>Server-sent events. Runs after the request's time budget, so it sets its own limits.</summary>
    private sealed class DeviceStream(StreamBinding binding, Guid device, DeviceHub hub, DeviceStreamOptions options, TimeSpan lifetime) : IResult
    {
        public async Task ExecuteAsync(HttpContext context)
        {
            var stopping = context.RequestServices.GetService<IHostApplicationLifetime>()?.ApplicationStopping ?? default;
            using var end = CancellationTokenSource.CreateLinkedTokenSource(context.RequestAborted, stopping, binding.Ended);
            end.CancelAfter(lifetime);
            using var connection = hub.Connect(binding.Tenant, binding.Recipient, device);
            if (connection is null)
            {
                context.Response.Headers.RetryAfter = "60";
                await NotifyEndpoints.Error(503, "unavailable").ExecuteAsync(context);
                return;
            }
            var response = context.Response;
            try
            {
                // Checked again now that a removal can find this connection and end it.
                if (!await binding.Store.DeviceSeenAsync(binding.Tenant, binding.Recipient, device, end.Token))
                {
                    await Unavailable().ExecuteAsync(context);
                    return;
                }
                response.ContentType = "text/event-stream";
                response.Headers["X-Accel-Buffering"] = "no";
                context.Features.Get<IHttpResponseBodyFeature>()?.DisableBuffering();
                await WriteAsync(context, ": connected\n\n"u8.ToArray(), end.Token);
                long checkedAt = Stopwatch.GetTimestamp();
                while (true)
                {
                    var wait = options.Heartbeat - Stopwatch.GetElapsedTime(checkedAt);
                    if (wait <= TimeSpan.Zero)
                    {
                        if (!await binding.Store.DeviceSeenAsync(binding.Tenant, binding.Recipient, device, end.Token)) return;
                        await WriteAsync(context, ": keep-alive\n\n"u8.ToArray(), end.Token);
                        checkedAt = Stopwatch.GetTimestamp();
                        continue;
                    }
                    var (open, delivery) = await connection.NextAsync(wait, end.Token);
                    if (!open) return;
                    if (delivery is not null) await WriteAsync(context, Frame(delivery), end.Token);
                }
            }
            // Ending is the normal outcome of every case below: the device reconnects.
            catch (OperationCanceledException) { }
            catch (IOException) { }
            catch (StoreException) when (response.HasStarted) { }
            catch (StoreException e)
            {
                await (e.Failure == StoreFailure.Denied ? NotifyEndpoints.Error(403, "forbidden")
                    : NotifyEndpoints.Error(503, "unavailable")).ExecuteAsync(context);
            }
        }

        // The serializer escapes line breaks, so content cannot start another field or event.
        private static byte[] Frame(OutgoingDelivery d) => [.. "event: notification\ndata: "u8,
            .. JsonSerializer.SerializeToUtf8Bytes(new { eventId = d.EventId, generation = d.Generation, sequence = d.Sequence,
                topic = d.Topic, payload = d.Payload, createdUtc = d.CreatedUtc,
                publisher = new { id = d.Publisher, name = d.PublisherName } }), .. "\n\n"u8];

        private async Task WriteAsync(HttpContext context, byte[] bytes, CancellationToken ct)
        {
            using var limit = CancellationTokenSource.CreateLinkedTokenSource(ct);
            limit.CancelAfter(options.WriteTimeout);
            try
            {
                await context.Response.Body.WriteAsync(bytes, limit.Token);
                await context.Response.Body.FlushAsync(limit.Token);
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested) { context.Abort(); throw; }
        }
    }
}
