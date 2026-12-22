using System.Net;
using System.Net.Http.Headers;
using System.Security.Claims;
using System.Text;
using System.Text.Json;
using GoreeCloud.Notify.Api;
using GoreeCloud.Notify.Delivery;
using GoreeCloud.Notify.Postgres;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;

/// <summary>Call limits and grant changes in a running host, over HTTP with the real database.</summary>
internal static class OperationsFixture
{
    private static readonly Guid DeviceTenant = Guid.Parse("00000000-0000-0000-0000-000000000750");
    private static readonly Guid Owner = Guid.Parse("00000000-0000-0000-0000-000000000751");
    private static readonly Guid Guest = Guid.Parse("00000000-0000-0000-0000-000000000752");
    private static int checks;

    private static void Check(bool condition, string label)
    {
        if (!condition) throw new Exception("FAIL " + label);
        checks++;
        Console.WriteLine("PASS operations " + label);
    }

    private static Task<AdmittedStorage> Open(string login, StorageCapability capability) => SecureConnection.OpenAdmittedAsync(
        "localhost", 5432, "notify_fixture", login, File.ReadAllText("/fixture-tls/password"), "/fixture-tls/ca.crt", capability, 4);

    /// <summary>Holds chosen calls inside the authorizer, so that they are certainly running at the same time.</summary>
    private sealed class Holding(IStreamAuthorizer inner) : IStreamAuthorizer
    {
        internal TaskCompletionSource? Gate;
        internal int Held;
        public async ValueTask<StreamBinding?> AuthorizeAsync(ClaimsPrincipal principal, StreamOperation operation, CancellationToken cancellationToken)
        {
            if (Gate is { } gate) { Interlocked.Increment(ref Held); await gate.Task.WaitAsync(cancellationToken); }
            return await inner.AuthorizeAsync(principal, operation, cancellationToken);
        }
    }

    private sealed class Host(WebApplication app, HttpClient client) : IAsyncDisposable
    {
        internal static async Task<Host> StartAsync(IStreamAuthorizer authorizer, NotifyLimits? limits)
        {
            var builder = WebApplication.CreateSlimBuilder();
            builder.Logging.ClearProviders();
            builder.WebHost.ConfigureKestrel(k => { k.Listen(IPAddress.Loopback, 0); k.AddServerHeader = false; });
            // Here each made-up token is simply the subject's name.
            builder.Services.AddSingleton(new FixtureTokens(new[] { "publisher", "recipient", "stranger", "owner", "guest" }.ToDictionary(n => n)));
            builder.Services.AddSingleton(new DeviceHub());
            builder.Services.AddSingleton(authorizer);
            if (limits is not null) builder.Services.AddSingleton(limits);
            builder.Services.AddAuthentication(HttpFixture.Scheme).AddScheme<AuthenticationSchemeOptions, FixtureAuth>(HttpFixture.Scheme, _ => { });
            builder.Services.AddAuthorization(o => o.AddPolicy(NotifyEndpoints.Policy, p => p.AddAuthenticationSchemes(HttpFixture.Scheme).RequireAuthenticatedUser()));
            var app = builder.Build();
            app.UseAuthentication();
            app.UseAuthorization();
            app.MapNotifyV1();
            app.MapNotifyDevicesV1(new() { Heartbeat = TimeSpan.FromMilliseconds(300), WriteTimeout = TimeSpan.FromSeconds(2) });
            await app.StartAsync();
            return new(app, new HttpClient { BaseAddress = new Uri(app.Urls.Single()), Timeout = TimeSpan.FromSeconds(30) });
        }

        internal async Task<(int Code, string? Error, int? RetryAfter)> Call(HttpMethod method, string path, string who, string? json = null, CancellationToken ct = default)
        {
            using var request = new HttpRequestMessage(method, path);
            request.Headers.Authorization = new("Bearer", who);
            if (json is not null) request.Content = new StringContent(json, Encoding.UTF8, "application/json");
            if (path == Events && method == HttpMethod.Post) request.Headers.Add("Idempotency-Key", Guid.NewGuid().ToString());
            using var response = await client.SendAsync(request, ct);
            string text = await response.Content.ReadAsStringAsync(ct);
            if (response.Headers.CacheControl?.NoStore != true) throw new Exception("FAIL no-store");
            return ((int)response.StatusCode, response.IsSuccessStatusCode ? null : JsonDocument.Parse(text).RootElement.GetProperty("error").GetString(),
                (int?)response.Headers.RetryAfter?.Delta?.TotalSeconds);
        }

        internal async Task<StreamReader> Listen(Guid device, string who)
        {
            var request = new HttpRequestMessage(HttpMethod.Get, $"{Devices}/{device}/stream");
            request.Headers.Authorization = new("Bearer", who);
            var response = await client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead);
            if (response.StatusCode != HttpStatusCode.OK) throw new Exception("FAIL stream " + response.StatusCode);
            return new StreamReader(await response.Content.ReadAsStreamAsync());
        }

        internal async Task<Guid> Register(string who)
        {
            var id = Guid.NewGuid();
            if ((await Call(HttpMethod.Put, $"{Devices}/{id}", who, """{"name":"Operations phone"}""")).Code != 201) throw new Exception("FAIL register");
            return id;
        }

        public async ValueTask DisposeAsync() { client.Dispose(); await app.StopAsync(); await app.DisposeAsync(); }
    }

    private const string Events = "/v1/notifications", Consents = "/v1/delivery-consents", Devices = "/v1/devices";
    private const string Body = """{"topic":"alerts/security","payload":{"body":"Operations synthetic"}}""";

    /// <summary>Reads until the server ends the stream. Never cancelled, because that would end it from this side.</summary>
    private static async Task Watch(StreamReader stream)
    {
        try { while (await stream.ReadLineAsync() is not null) { } }
        catch (IOException) { }
    }

    private static async Task<bool> Ends(Task watched, double seconds) => await Task.WhenAny(watched, Task.Delay(TimeSpan.FromSeconds(seconds))) == watched;

    private static async Task Until(Func<bool> done)
    {
        for (int i = 0; i < 200 && !done(); i++) await Task.Delay(25);
        if (!done()) throw new Exception("FAIL wait");
    }

    public static async Task RunAsync()
    {
        // Earlier fixtures leave the owner at the limit of eight devices.
        await using (var storage = await Open("fixture_secure_device", StorageCapability.Recipient))
            foreach (var old in await storage.Store.ListDevicesAsync(DeviceTenant, Owner)) await storage.Store.RevokeDeviceAsync(DeviceTenant, Owner, old.Device);
        await LimitsAsync();
        await GrantsAsync();
        Console.WriteLine($"OPERATIONS_FIXTURE_PASSED {checks} checks");
    }

    private static async Task LimitsAsync()
    {
        await using var pub = await Open("fixture_secure_publisher", StorageCapability.Publisher);
        await using var read = await Open("fixture_secure_reader", StorageCapability.Recipient);
        await using var manage = await Open("fixture_secure_manager", StorageCapability.Recipient);
        await using var device = await Open("fixture_secure_device", StorageCapability.Recipient);
        IssuerStreamAuthorizer Grants() => new(HttpFixture.Issuer, HttpFixture.Scheme,
        [
            new("publisher", StreamOperation.Publish, HttpFixture.Tenant, HttpFixture.Recipient, pub),
            new("recipient", StreamOperation.Replay, HttpFixture.Tenant, HttpFixture.Recipient, read),
            new("recipient", StreamOperation.ManageConsent, HttpFixture.Tenant, HttpFixture.Recipient, manage),
            new("owner", StreamOperation.UseDevices, DeviceTenant, Owner, device)
        ]);

        await using (var host = await Host.StartAsync(Grants(), new(new() { Publish = new(3, 1), Replay = new(2, 1) })))
        {
            for (int i = 0; i < 3; i++) if ((await host.Call(HttpMethod.Post, Events, "publisher", Body)).Code != 201) throw new Exception("FAIL burst");
            var refused = await host.Call(HttpMethod.Post, Events, "publisher", Body);
            Check(refused is (429, "rate_limited", >= 1), "fourth quick publication refused with a waiting time");
            Check((await host.Call(HttpMethod.Get, Consents, "recipient")).Code == 200 && (await host.Call(HttpMethod.Get, Events, "recipient")).Code == 200, "other callers are not affected");
            await host.Call(HttpMethod.Get, Events, "recipient");
            Check((await host.Call(HttpMethod.Get, Events, "recipient")).Code == 429 && (await host.Call(HttpMethod.Get, Consents, "recipient")).Code == 200, "each operation has its own budget");
            var strangers = new List<int>();
            for (int i = 0; i < 3; i++) strangers.Add((await host.Call(HttpMethod.Get, Events, "stranger")).Code);
            Check(strangers is [403, 403, 429], "a caller without a grant is limited too");
            await Task.Delay(TimeSpan.FromSeconds(refused.RetryAfter!.Value + 0.5));
            Check((await host.Call(HttpMethod.Post, Events, "publisher", Body)).Code == 201, "allowed again after the waiting time");
        }

        var holding = new Holding(Grants());
        await using (var host = await Host.StartAsync(holding, new(new() { MaxConcurrent = 3, MaxConcurrentPerCaller = 2 })))
        {
            holding.Gate = new(TaskCreationOptions.RunContinuationsAsynchronously);
            var running = new List<Task<(int Code, string?, int?)>> { host.Call(HttpMethod.Get, Events, "recipient"), host.Call(HttpMethod.Get, Consents, "recipient") };
            await Until(() => holding.Held == 2);
            Check(await host.Call(HttpMethod.Get, Events, "recipient") is (429, "rate_limited", 1), "third call at the same time by one caller refused");
            running.Add(host.Call(HttpMethod.Post, Events, "publisher", Body));
            await Until(() => holding.Held == 3);
            Check(await host.Call(HttpMethod.Get, Devices, "owner") is (503, "unavailable", 1), "call above the total refused as an outage, not as the caller's fault");
            holding.Gate.SetResult();
            holding.Gate = null;
            Check((await Task.WhenAll(running)).All(r => r.Code is 200 or 201), "the calls that were running complete");

            holding.Gate = new(TaskCreationOptions.RunContinuationsAsynchronously);
            holding.Held = 0;
            using (var leave = new CancellationTokenSource())
            {
                var left = new[] { host.Call(HttpMethod.Get, Events, "recipient", ct: leave.Token), host.Call(HttpMethod.Get, Consents, "recipient", ct: leave.Token) };
                await Until(() => holding.Held == 2);
                await leave.CancelAsync();
                foreach (var call in left) try { await call; } catch (OperationCanceledException) { }
            }
            holding.Gate = null;
            int code = 0;
            for (int i = 0; i < 40 && code != 200; i++) { await Task.Delay(50); code = (await host.Call(HttpMethod.Get, Events, "recipient")).Code; }
            Check(code == 200, "callers that hang up give their places back");
        }

        await using (var host = await Host.StartAsync(Grants(), new(new() { MaxConcurrent = 1, MaxConcurrentPerCaller = 1 })))
        {
            var phone = await host.Register("owner");
            using var stream = await host.Listen(phone, "owner");
            await stream.ReadLineAsync();
            Check((await host.Call(HttpMethod.Get, Devices, "owner")).Code == 200, "an open alert stream takes no place from other calls");
            await host.Call(HttpMethod.Delete, $"{Devices}/{phone}", "owner");
        }

        await using (var host = await Host.StartAsync(Grants(), null))
        {
            int allowed = 0;
            while (allowed <= 200 && (await host.Call(HttpMethod.Get, Consents, "recipient")).Code == 200) allowed++;
            Check(allowed is >= 30 and < 60, "a host that sets no limits still gets the defaults");
        }

        foreach (var (label, bad) in new (string, NotifyLimitOptions)[]
        {
            ("zero burst", new() { Publish = new(0, 1) }), ("zero refill", new() { Replay = new(1, 0) }), ("missing rate", new() { UseDevices = null! }),
            ("zero total", new() { MaxConcurrent = 0 }), ("caller above total", new() { MaxConcurrent = 4, MaxConcurrentPerCaller = 5 })
        })
        {
            bool rejected = false;
            try { using var limits = new NotifyLimits(bad); } catch (ArgumentException) { rejected = true; }
            Check(rejected, label + " is not accepted as a limit");
        }
    }

    private static async Task GrantsAsync()
    {
        static StreamGrant Use(string who, Guid recipient, AdmittedStorage storage) => new(who, StreamOperation.UseDevices, DeviceTenant, recipient, storage);
        static ClaimsPrincipal Caller(string who) => new(new ClaimsIdentity([new("iss", HttpFixture.Issuer), new("sub", who)], HttpFixture.Scheme));
        async Task<bool> Closed(AdmittedStorage storage, Guid recipient)
        {
            try { await storage.Store.ListDevicesAsync(DeviceTenant, recipient); return false; }
            catch (Exception e) when (e is StoreException or ObjectDisposedException) { return true; }
        }
        var owner = Use("owner", Owner, await Open("fixture_secure_device", StorageCapability.Recipient));
        var guest = Use("guest", Guest, await Open("fixture_secure_guest", StorageCapability.Recipient));
        await using var live = new LiveStreamAuthorizer(HttpFixture.Issuer, HttpFixture.Scheme, [owner, guest], TimeSpan.FromSeconds(5));
        await using var host = await Host.StartAsync(live, new(new() { UseDevices = new(5000, 1000), MaxConcurrentPerCaller = 64 }));
        var ownerPhone = await host.Register("owner");
        var guestPhone = await host.Register("guest");
        using var ownerStream = await host.Listen(ownerPhone, "owner");
        using var guestStream = await host.Listen(guestPhone, "guest");
        await ownerStream.ReadLineAsync();
        await guestStream.ReadLineAsync();
        Task ownerEnds = Watch(ownerStream), guestEnds = Watch(guestStream);

        // Remove one person.
        var change = live.ReplaceAsync([owner]);
        Check(await Ends(guestEnds, 3), "a removed person's open stream ends at once");
        await change;
        Check(await host.Call(HttpMethod.Get, Devices, "guest") is (403, "forbidden", _), "a removed person is refused");
        Check(await Closed(guest.Storage, Guest), "a removed person's database access is closed");
        Check((await host.Call(HttpMethod.Get, Devices, "owner")).Code == 200 && !await Ends(ownerEnds, 1), "everyone else carries on, with their stream open");

        // Lists that must not be accepted.
        await using var spare = await Open("fixture_secure_guest", StorageCapability.Recipient);
        await using var twin = await Open("fixture_secure_device", StorageCapability.Recipient);
        foreach (var (label, list) in new (string, StreamGrant[])[]
        {
            ("empty list", []), ("closed storage", [owner, guest]), ("storage moved to another person", [Use("guest", Owner, owner.Storage)]),
            ("storage moved to another recipient", [Use("owner", Guest, owner.Storage)]), ("one login twice", [owner, Use("guest", Guest, twin)]),
            ("one person twice", [owner, Use("owner", Guest, spare)])
        })
        {
            bool rejected = false;
            try { await live.ReplaceAsync(list); } catch (ArgumentException) { rejected = true; }
            Check(rejected && (await host.Call(HttpMethod.Get, Devices, "owner")).Code == 200, label + " is rejected and changes nothing");
        }

        // A new credential for the same person, while a call is running.
        var binding = await live.AuthorizeAsync(Caller("owner"), StreamOperation.UseDevices, default);
        var before = owner;
        owner = Use("owner", Owner, twin);
        change = live.ReplaceAsync([owner]);
        Check((await live.AuthorizeAsync(Caller("owner"), StreamOperation.UseDevices, default)) is { } now && ReferenceEquals(now.Store, twin.Store) && Release(now), "new calls use the new credential at once");
        Check(!change.IsCompleted && (await binding!.Store.ListDevicesAsync(DeviceTenant, Owner)).Count > 0, "a running call finishes with the old credential");
        binding!.Lease!.Dispose();
        binding.Lease.Dispose();
        await change.WaitAsync(TimeSpan.FromSeconds(4));
        Check(await Closed(before.Storage, Owner), "the old credential is closed after the last call");
        Check(await Ends(ownerEnds, 2), "a stream on the old credential ends");
        using (var again = await host.Listen(ownerPhone, "owner")) Check(await again.ReadLineAsync() == ": connected", "the device connects again with the new one");

        // Many calls while the credential changes over and over.
        using var stop = new CancellationTokenSource();
        int answered = 0;
        var callers = Enumerable.Range(0, 12).Select(_ => Task.Run(async () =>
        {
            while (!stop.IsCancellationRequested)
            {
                var (code, error, _) = await host.Call(HttpMethod.Get, Devices, "owner");
                if (code != 200) throw new Exception($"FAIL call during a change: {code} {error}");
                Interlocked.Increment(ref answered);
            }
        })).ToArray();
        for (int i = 0; i < 25; i++)
        {
            owner = Use("owner", Owner, await Open("fixture_secure_device", StorageCapability.Recipient));
            await live.ReplaceAsync([owner]);
        }
        await stop.CancelAsync();
        await Task.WhenAll(callers);
        Check(answered > 100, $"no call fails during 25 changes ({answered} calls)");

        // A call that never ends cannot keep old access alive.
        await using var impatient = new LiveStreamAuthorizer(HttpFixture.Issuer, HttpFixture.Scheme, [Use("guest", Guest, spare)], TimeSpan.FromMilliseconds(300));
        var stuck = await impatient.AuthorizeAsync(Caller("guest"), StreamOperation.UseDevices, default);
        await impatient.DisposeAsync().AsTask().WaitAsync(TimeSpan.FromSeconds(3));
        Check(stuck!.Ended.IsCancellationRequested && await Closed(spare, Guest), "old access closes after the waiting time even if a call never ends");
        Check(await impatient.AuthorizeAsync(Caller("guest"), StreamOperation.UseDevices, default) is null, "nobody is allowed after shutdown");
        bool refused = false;
        try { await impatient.ReplaceAsync([owner]); } catch (ObjectDisposedException) { refused = true; }
        Check(refused, "no change is accepted after shutdown");
        await host.Call(HttpMethod.Delete, $"{Devices}/{ownerPhone}", "owner");

        static bool Release(StreamBinding used) { used.Lease!.Dispose(); return true; }
    }
}
