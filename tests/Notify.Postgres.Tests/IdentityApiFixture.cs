using System.Net;
using System.Net.Http.Headers;
using System.Text;
using System.Text.Json;
using GoreeCloud.Notify.Api;
using GoreeCloud.Notify.Identity;
using GoreeCloud.Notify.Postgres;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;

/// <summary>The real sign-in handler, permission rule, endpoints and database together. Only the issuer is a stand-in.</summary>
internal static class IdentityApiFixture
{
    private sealed class Lines : ILoggerProvider
    {
        internal readonly System.Collections.Concurrent.ConcurrentQueue<(string Source, string Text)> Written = new();
        public ILogger CreateLogger(string categoryName) => new Line(categoryName, Written);
        public void Dispose() { }
    }
    private sealed class Line(string source, System.Collections.Concurrent.ConcurrentQueue<(string, string)> written) : ILogger
    {
        public IDisposable? BeginScope<TState>(TState state) where TState : notnull => null;
        public bool IsEnabled(LogLevel logLevel) => true;
        public void Log<TState>(LogLevel logLevel, EventId eventId, TState state, Exception? exception, Func<TState, Exception?, string> formatter)
            => written.Enqueue((source, formatter(state, exception) + exception));
    }

    public static async Task RunAsync()
    {
        string password = File.ReadAllText("/fixture-tls/password");
        Task<AdmittedStorage> Open(string login, StorageCapability capability) => SecureConnection.OpenAdmittedAsync(
            "localhost", 5432, "notify_fixture", login, password, "/fixture-tls/ca.crt", capability, 2);
        await using var pub = await Open("fixture_secure_publisher", StorageCapability.Publisher);
        await using var read = await Open("fixture_secure_reader", StorageCapability.Recipient);
        await using var manage = await Open("fixture_secure_manager", StorageCapability.Recipient);
        await using var remove = await Open("fixture_secure_deleter", StorageCapability.Recipient);
        const string Publisher = FakeIssuer.Service + "-subject", Owner = FakeIssuer.Person + "-subject";
        var issuer = new FakeIssuer();
        using var verifier = await AccessTokenVerifier.ConnectAsync(issuer.Options(checks: new(60, 1)));
        var log = new Lines();
        var builder = WebApplication.CreateSlimBuilder();
        builder.Logging.ClearProviders();
        builder.Logging.SetMinimumLevel(LogLevel.Trace);
        builder.Logging.AddProvider(log);
        builder.WebHost.ConfigureKestrel(k => { k.Listen(IPAddress.Loopback, 0); k.AddServerHeader = false; });
        builder.Services.AddNotifyIdentity(verifier);
        builder.Services.AddSingleton(new GoreeCloud.Notify.Delivery.DeviceHub());
        builder.Services.AddSingleton<IStreamAuthorizer>(new IssuerStreamAuthorizer(FakeIssuer.Issuer, AccessTokenAuthentication.Scheme,
        [
            new(Publisher, StreamOperation.Publish, HttpFixture.Tenant, HttpFixture.Recipient, pub),
            new(Owner, StreamOperation.Replay, HttpFixture.Tenant, HttpFixture.Recipient, read),
            new(Owner, StreamOperation.ManageConsent, HttpFixture.Tenant, HttpFixture.Recipient, manage),
            new(Owner, StreamOperation.DeleteEvents, HttpFixture.Tenant, HttpFixture.Recipient, remove)
        ]));
        await using var app = builder.Build();
        app.UseAuthentication();
        app.UseAuthorization();
        app.MapNotifyV1();
        app.MapNotifyDevicesV1(new());
        app.MapNotifySignInMetadata("https://notify.example.invalid/family", FakeIssuer.Issuer);
        await app.StartAsync();
        using var client = new HttpClient { BaseAddress = new Uri(app.Urls.Single()), Timeout = TimeSpan.FromSeconds(20) };
        var used = new List<string>();
        int checks = 0;
        async Task Expect(int code, string? error, string? challenge, string label, HttpMethod method, string path, string? token, string? json = null, string scheme = "Bearer")
        {
            using var request = new HttpRequestMessage(method, path);
            if (token is not null) { request.Headers.TryAddWithoutValidation("Authorization", scheme + " " + token); used.Add(token); }
            if (method == HttpMethod.Post && path == "/v1/notifications") request.Headers.Add("Idempotency-Key", "identity-key");
            if (json is not null) request.Content = new StringContent(json, Encoding.UTF8, "application/json");
            using var response = await client.SendAsync(request);
            string text = await response.Content.ReadAsStringAsync();
            string? got = code >= 400 ? JsonDocument.Parse(text).RootElement.GetProperty("error").GetString() : null;
            string given = response.Headers.WwwAuthenticate.ToString();
            if ((int)response.StatusCode != code || got != error || given != (challenge ?? "") || response.Headers.CacheControl?.NoStore != true)
                throw new Exception($"FAIL {label}: {(int)response.StatusCode} {got} '{given}'");
            checks++;
            Console.WriteLine("PASS identity HTTP " + label);
        }
        const string Events = "/v1/notifications", Consents = "/v1/delivery-consents", Invalid = "Bearer error=\"invalid_token\"";
        const string Body = """{"topic":"alerts/security","payload":{"body":"Identity synthetic"}}""";
        const string Ids = """{"eventIds":["00000000-0000-0000-0000-00000000dead"]}""";
        string PersonToken(string scope, string? subject = null) => issuer.Token(issuer.Claims(FakeIssuer.Person, scope, subject));
        string ServiceToken(string scope, string? subject = null) => issuer.Token(issuer.Claims(FakeIssuer.Service, scope, subject));
        static string Missing(string scope) => $"Bearer error=\"insufficient_scope\", scope=\"{scope}\"";

        using (var response = await client.GetAsync("/.well-known/oauth-protected-resource/family"))
        {
            var about = JsonDocument.Parse(await response.Content.ReadAsStringAsync()).RootElement;
            if (!response.IsSuccessStatusCode || about.GetProperty("resource").GetString() != "https://notify.example.invalid/family" ||
                about.GetProperty("authorization_servers").EnumerateArray().Single().GetString() != FakeIssuer.Issuer ||
                about.GetProperty("scopes_supported").GetArrayLength() != 5) throw new Exception("FAIL sign-in metadata");
            checks++;
            Console.WriteLine("PASS identity HTTP anyone can read where to sign in");
        }
        foreach (string bad in new[] { "http://notify.example.invalid", "https://notify.example.invalid/", "https://u@notify.example.invalid", "https://notify.example.invalid?a", "notify.example.invalid", "" })
        {
            try { app.MapNotifySignInMetadata(bad, FakeIssuer.Issuer); } catch (ArgumentException) { continue; }
            throw new Exception("FAIL unusable address accepted: " + bad);
        }
        checks++;
        await Expect(201, null, null, "service publishes", HttpMethod.Post, Events, ServiceToken("notify.events.publish"), Body);
        await Expect(200, null, null, "person reads", HttpMethod.Get, Events, PersonToken("notify.inbox.read"));
        await Expect(200, null, null, "person lists consent", HttpMethod.Get, Consents, PersonToken("notify.consents.manage"));

        // Each permission opens its own operation only, and only for its kind of caller.
        var operations = new (HttpMethod Method, string Path, string? Json, string Scope, bool Person)[]
        {
            (HttpMethod.Post, Events, Body, "notify.events.publish", false), (HttpMethod.Get, Events, null, "notify.inbox.read", true),
            (HttpMethod.Post, Events + "/delete", Ids, "notify.inbox.delete", true), (HttpMethod.Get, Consents, null, "notify.consents.manage", true),
            (HttpMethod.Put, Consents, "{}", "notify.consents.manage", true), (HttpMethod.Get, "/v1/devices", null, "notify.devices.use", true),
            (HttpMethod.Get, "/v1/quiet-hours", null, "notify.consents.manage", true), (HttpMethod.Put, "/v1/quiet-hours", "{}", "notify.consents.manage", true)
        };
        string all = string.Join(' ', operations.Select(o => o.Scope).Distinct());
        foreach (var o in operations)
        {
            string others = string.Join(' ', all.Split(' ').Where(s => s != o.Scope)), name = $"{o.Method} {o.Path}";
            await Expect(403, "insufficient_scope", Missing(o.Scope), name + " refused with every other permission", o.Method, o.Path, o.Person ? PersonToken(others) : ServiceToken(others), o.Json);
            await Expect(403, "insufficient_scope", Missing(o.Scope), name + " refused for the other kind of caller", o.Method, o.Path, o.Person ? ServiceToken(all) : PersonToken(all), o.Json);
            await Expect(403, "forbidden", null, name + " refused without a stream grant", o.Method, o.Path, o.Person ? PersonToken(all, "stranger") : ServiceToken(all, "stranger"), o.Json);
            await Expect(401, "unauthorized", "Bearer", name + " refused without sign-in", o.Method, o.Path, null, o.Json);
            string ended = o.Person ? PersonToken(all) : ServiceToken(all);
            issuer.Ended.Add(ended);
            await Expect(401, "unauthorized", Invalid, name + " refused after sign-out", o.Method, o.Path, ended, o.Json);
        }
        string reader = PersonToken("notify.inbox.read");
        await Expect(401, "unauthorized", Invalid, "Basic credentials refused", HttpMethod.Get, Events, "abc", scheme: "Basic");
        await Expect(401, "unauthorized", Invalid, "expired token refused", HttpMethod.Get, Events, issuer.Token(change: c => { c["iat"] = (long)c["iat"]! - 290; c["exp"] = (long)c["iat"]! + 10; }));
        await Expect(401, "unauthorized", "Bearer", "token in the address ignored", HttpMethod.Get, Events + "?access_token=" + reader, null);
        issuer.Override = a => a.EndsWith("/introspect", StringComparison.Ordinal) ? new(HttpStatusCode.ServiceUnavailable) : null;
        await Expect(503, "unavailable", null, "outage at Identity refuses the call", HttpMethod.Get, Events, reader);
        issuer.Override = _ => null;
        await Expect(200, null, null, "works again after the outage", HttpMethod.Get, Events, reader);
        int sent = 0;
        for (; sent < 200; sent++)
        {
            using var again = new HttpRequestMessage(HttpMethod.Get, Consents);
            again.Headers.Authorization = new AuthenticationHeaderValue("Bearer", reader);
            using var answer = await client.SendAsync(again);
            if (answer.StatusCode == HttpStatusCode.TooManyRequests) break;
        }
        int asked = issuer.Introspections;
        await Expect(429, "rate_limited", null, $"runaway caller refused after {sent} more calls", HttpMethod.Get, Consents, reader);
        if (sent >= 200 || issuer.Introspections != asked) throw new Exception("FAIL runaway caller");
        await app.StopAsync();
        if (!log.Written.Any(l => l.Text == "Access token refused: inactive")) throw new Exception("FAIL refusal reason not logged");
        var leaks = log.Written.Where(l => l.Text.Contains(issuer.Secret) || used.Append(reader).Any(t => t.Length > 20 && l.Text.Contains(t))).Select(l => l.Source).Distinct().ToArray();
        if (leaks.Length > 0) throw new Exception("FAIL token or secret logged by " + string.Join(", ", leaks));
        Console.WriteLine($"PASS identity HTTP log names reasons and holds no token or secret\nIDENTITY_API_FIXTURE_PASSED {checks + 1}");
    }
}
