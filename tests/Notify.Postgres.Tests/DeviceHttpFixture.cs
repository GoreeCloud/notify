using System.Diagnostics;
using System.Net;
using System.Net.Http.Headers;
using System.Net.Sockets;
using System.Security.Cryptography;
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

// The whole path: publish over HTTP, database, worker, event stream, confirmation over HTTP.
// Test-only host on loopback with random bearer values.
internal static class DeviceHttpFixture
{
    private static readonly Guid Tenant = Guid.Parse("00000000-0000-0000-0000-000000000750");
    private static readonly Guid Owner = Guid.Parse("00000000-0000-0000-0000-000000000751");
    private static readonly Guid Guest = Guid.Parse("00000000-0000-0000-0000-000000000752");
    private const string Devices = "/v1/devices";

    public static async Task RunAsync()
    {
        string password = File.ReadAllText("/fixture-tls/password");
        Task<AdmittedStorage> Open(string login, StorageCapability capability) => SecureConnection.OpenAdmittedAsync(
            "localhost", 5432, "notify_fixture", login, password, "/fixture-tls/ca.crt", capability, 4);
        await using var pub = await Open("fixture_secure_publisher", StorageCapability.Publisher);
        await using var owner = await Open("fixture_secure_device", StorageCapability.Recipient);
        await using var guest = await Open("fixture_secure_guest", StorageCapability.Recipient);
        await using var inbox = await Open("fixture_secure_inbox", StorageCapability.Recipient);
        await using var work = await Open("fixture_secure_worker", StorageCapability.Worker);
        var names = new[] { "publisher", "owner", "guest", "inbox", "unknown" };
        var tokens = names.ToDictionary(n => n, _ => Convert.ToHexString(RandomNumberGenerator.GetBytes(32)));
        var hub = new DeviceHub();
        var builder = WebApplication.CreateSlimBuilder();
        builder.Logging.ClearProviders();
        builder.WebHost.ConfigureKestrel(k => { k.Listen(IPAddress.Loopback, 0); k.AddServerHeader = false; });
        builder.Services.AddSingleton(new FixtureTokens(tokens.ToDictionary(t => t.Value, t => t.Key)));
        builder.Services.AddSingleton(hub);
        builder.Services.AddSingleton<IStreamAuthorizer>(new IssuerStreamAuthorizer(HttpFixture.Issuer, HttpFixture.Scheme,
        [
            new("publisher", StreamOperation.Publish, Tenant, Owner, pub),
            new("owner", StreamOperation.UseDevices, Tenant, Owner, owner),
            new("guest", StreamOperation.UseDevices, Tenant, Guest, guest),
            // Mapped by mistake: the database grant for this login covers the inbox only.
            new("inbox", StreamOperation.UseDevices, Tenant, Owner, inbox)
        ]));
        builder.Services.AddAuthentication(HttpFixture.Scheme).AddScheme<AuthenticationSchemeOptions, FixtureAuth>(HttpFixture.Scheme, _ => { });
        builder.Services.AddAuthorization(o => o.AddPolicy(NotifyEndpoints.Policy,
            p => p.AddAuthenticationSchemes(HttpFixture.Scheme).RequireAuthenticatedUser()));
        await using var app = builder.Build();
        app.UseAuthentication();
        app.UseAuthorization();
        app.MapNotifyV1();
        app.MapNotifyDevicesV1(new() { Heartbeat = TimeSpan.FromMilliseconds(400), WriteTimeout = TimeSpan.FromSeconds(2), MaxDuration = TimeSpan.FromSeconds(20) });
        await app.StartAsync();
        var address = new Uri(app.Urls.Single());
        using var client = new HttpClient { BaseAddress = address, Timeout = TimeSpan.FromSeconds(30) };
        int checks = 0;
        void Check(bool condition, string label)
        {
            if (!condition) throw new Exception("FAIL " + label);
            checks++;
            Console.WriteLine("PASS device HTTP " + label);
        }
        async Task<(HttpStatusCode Code, JsonElement Body)> Call(HttpMethod method, string path, string? who = "owner", string? json = null, string? key = null)
        {
            using var request = new HttpRequestMessage(method, path);
            if (who is not null) request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", tokens[who]);
            if (key is not null) request.Headers.Add("Idempotency-Key", key);
            if (json is not null) request.Content = new StringContent(json, Encoding.UTF8, "application/json");
            using var response = await client.SendAsync(request);
            string text = await response.Content.ReadAsStringAsync();
            if (text.Contains(password) || tokens.Values.Any(text.Contains) || text.Contains("Exception")) throw new Exception("FAIL response leak");
            if (text.Length > 0 && response.Headers.CacheControl?.NoStore != true) throw new Exception("FAIL no-store");
            using var parsed = JsonDocument.Parse(text.Length == 0 ? "{}" : text);
            return (response.StatusCode, parsed.RootElement.Clone());
        }
        async Task Expect(HttpStatusCode code, HttpMethod method, string path, string label, string? who = "owner", string? json = null)
            => Check((await Call(method, path, who, json)).Code == code, label);
        static string Named(string name) => JsonSerializer.Serialize(new { name });
        async Task<Guid> Register(string name, string who = "owner")
        {
            var id = Guid.NewGuid();
            if ((await Call(HttpMethod.Put, $"{Devices}/{id}", who, Named(name))).Code != HttpStatusCode.Created) throw new Exception("FAIL register");
            return id;
        }
        async Task<Guid> Publish(string key, object? payload = null)
        {
            var (code, body) = await Call(HttpMethod.Post, "/v1/notifications", "publisher",
                JsonSerializer.Serialize(new { topic = "alerts/device", payload = payload ?? new { body = key } }), key);
            if (code != HttpStatusCode.Created) throw new Exception("FAIL publish");
            return body.GetProperty("eventId").GetGuid();
        }
        async Task<bool> Confirm(Guid device, Guid eventId, long generation, string who = "owner")
        {
            var (code, body) = await Call(HttpMethod.Post, $"{Devices}/{device}/confirmations", who, JsonSerializer.Serialize(new { eventId, generation }));
            return code == HttpStatusCode.OK && body.GetProperty("confirmed").GetBoolean();
        }
        async Task<EventStream> Listen(Guid device, int? tokenSeconds = null)
        {
            var request = new HttpRequestMessage(HttpMethod.Get, $"{Devices}/{device}/stream");
            request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", tokens["owner"]);
            if (tokenSeconds is { } s) request.Headers.Add("X-Fixture-Token-Seconds", s.ToString());
            var response = await client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead);
            return new EventStream(response, new StreamReader(await response.Content.ReadAsStreamAsync(), Encoding.UTF8));
        }
        async Task Gone(Guid device, string label)
        {
            for (int i = 0; i < 50 && hub.IsConnected(Tenant, Owner, device); i++) await Task.Delay(100);
            Check(!hub.IsConnected(Tenant, Owner, device), label);
        }

        // Access
        string any = $"{Devices}/{Guid.NewGuid()}";
        foreach (var (method, path, json) in new[] { (HttpMethod.Get, Devices, null), (HttpMethod.Put, any, Named("Phone")), (HttpMethod.Delete, any, null),
            (HttpMethod.Get, any + "/stream", null), (HttpMethod.Post, any + "/confirmations", $$"""{"eventId":"{{Guid.NewGuid()}}","generation":1}""") })
        {
            await Expect(HttpStatusCode.Unauthorized, method, path, $"anonymous {method} denied", null, json);
            await Expect(HttpStatusCode.Forbidden, method, path, $"unmapped {method} denied", "unknown", json);
            await Expect(HttpStatusCode.Forbidden, method, path, $"publisher {method} denied", "publisher", json);
            if (method != HttpMethod.Post) await Expect(HttpStatusCode.Forbidden, method, path, $"inbox-only {method} denied by the database", "inbox", json);
        }

        // Registration
        var phone = Guid.NewGuid();
        string phonePath = $"{Devices}/{phone}";
        await Expect(HttpStatusCode.NotFound, HttpMethod.Get, phonePath + "/stream", "unregistered device cannot listen");
        await Expect(HttpStatusCode.Created, HttpMethod.Put, phonePath, "device registered", json: Named("Kitchen phone"));
        await Expect(HttpStatusCode.OK, HttpMethod.Put, phonePath, "repeat renames", json: Named("Hall phone"));
        foreach (var (json, label) in new[] { (Named(""), "empty name"), (Named(new string('x', 61)), "long name"), (Named("a\u202eb"), "direction-changing name"),
            (Named("a\nb"), "line break in name"), ("""{"name":"\ud800"}""", "invalid text"), ("""{"name":1}""", "non-text name"), ("""{"name":"x","recipient":"y"}""", "extra field"), ("[]", "wrong shape") })
            await Expect(HttpStatusCode.BadRequest, HttpMethod.Put, phonePath, label + " refused", json: json);
        await Expect(HttpStatusCode.BadRequest, HttpMethod.Put, $"{Devices}/not-an-id", "malformed ID refused", json: Named("x"));
        await Expect(HttpStatusCode.BadRequest, HttpMethod.Put, $"{Devices}/{Guid.Empty}", "empty ID refused", json: Named("x"));
        await Expect(HttpStatusCode.BadRequest, HttpMethod.Get, Devices + "?recipient=x", "scope query refused");
        await Expect(HttpStatusCode.BadRequest, HttpMethod.Get, phonePath + "/stream?after=1", "stream query refused");
        var list = (await Call(HttpMethod.Get, Devices)).Body.GetProperty("devices");
        Check(list.GetArrayLength() == 1 && list[0].GetProperty("name").GetString() == "Hall phone" && !list[0].GetProperty("connected").GetBoolean()
            && list[0].GetProperty("lastSeenUtc").ValueKind == JsonValueKind.Null, "list shows the device");
        Check((await Call(HttpMethod.Get, Devices, "guest")).Body.GetProperty("devices").GetArrayLength() == 0, "another recipient sees nothing");
        await Expect(HttpStatusCode.NotFound, HttpMethod.Get, phonePath + "/stream", "another recipient cannot listen as this device", "guest");
        Check(!(await Call(HttpMethod.Delete, phonePath, "guest")).Body.GetProperty("removed").GetBoolean(), "another recipient cannot remove it");

        // Delivery. The first alert is published while no device is connected.
        using var stopWorker = new CancellationTokenSource();
        var worker = new DeliveryWorker(new AdmittedDeliveryStore(work), hub, Tenant, new()
        { LeaseSeconds = 15, ConfirmTimeout = TimeSpan.FromSeconds(3), PollInterval = TimeSpan.FromMilliseconds(100) }).RunAsync(stopWorker.Token);
        var early = await Publish("early");
        await Task.Delay(1500);
        using (var stream = await Listen(phone))
        {
            Check(stream.Response.StatusCode == HttpStatusCode.OK && stream.Response.Content.Headers.ContentType?.MediaType == "text/event-stream"
                && stream.Response.Headers.CacheControl?.NoStore == true, "stream opens, no-store");
            var item = await stream.NextAsync();
            Check(item.GetProperty("eventId").GetGuid() == early && item.GetProperty("generation").GetInt64() == 1, "waiting alert arrives on connecting, first attempt");
            Check(item.GetProperty("publisher").GetProperty("name").GetString() == "Stream Fixture" && item.GetProperty("sequence").GetInt64() == 1
                && item.GetProperty("topic").GetString() == "alerts/device" && item.GetProperty("payload").GetProperty("body").GetString() == "early", "alert complete");
            Check(!await Confirm(phone, early, 2) && !await Confirm(phone, Guid.NewGuid(), 1) && !await Confirm(Guid.NewGuid(), early, 1)
                && !await Confirm(phone, early, 1, "guest"), "wrong generation, event, device and recipient cannot confirm");
            foreach (var bad in new[] { "{}", """{"eventId":"x","generation":1}""", $$"""{"eventId":"{{early}}","generation":0}""", $$"""{"eventId":"{{early}}","generation":"1"}""", $$"""{"eventId":"{{early}}","generation":1.5}""" })
                if ((await Call(HttpMethod.Post, phonePath + "/confirmations", "owner", bad)).Code != HttpStatusCode.BadRequest) throw new Exception("FAIL confirmation " + bad);
            Check(true, "malformed confirmations refused");
            Check(await Confirm(phone, early, 1) && !await Confirm(phone, early, 1), "confirmed once");
            const string tricky = "line\n\ndata: {\"eventId\":\"forged\"}\r\nevent: x é ☂";
            var live = await Publish("live", new { body = tricky });
            item = await stream.NextAsync();
            Check(item.GetProperty("eventId").GetGuid() == live && item.GetProperty("payload").GetProperty("body").GetString() == tricky,
                "live alert arrives, line breaks cannot forge an event");
            await Confirm(phone, live, item.GetProperty("generation").GetInt64());
            list = (await Call(HttpMethod.Get, Devices)).Body.GetProperty("devices");
            Check(list[0].GetProperty("connected").GetBoolean() && list[0].GetProperty("lastSeenUtc").ValueKind == JsonValueKind.String, "list shows it connected");
            Check(await stream.HeartbeatAsync(), "keep-alive while idle");
            using var second = await Listen(phone);
            Check(await stream.EndedAsync() && second.Response.IsSuccessStatusCode, "reconnecting ends the earlier stream");
            var again = await Publish("again");
            item = await second.NextAsync();
            Check(item.GetProperty("eventId").GetGuid() == again && await Confirm(phone, again, item.GetProperty("generation").GetInt64()), "delivery continues on the new stream");
        }
        await Gone(phone, "closing the app frees the connection");

        // A test alert: asked for by the person, with fixed words, on the same way as every other alert.
        const string test = Devices + "/test-alert";
        await Expect(HttpStatusCode.Unauthorized, HttpMethod.Post, test, "anonymous test alert denied", null);
        foreach (string who in new[] { "unknown", "publisher", "inbox" }) await Expect(HttpStatusCode.Forbidden, HttpMethod.Post, test, $"{who} test alert denied", who);
        await Expect(HttpStatusCode.BadRequest, HttpMethod.Post, test, "own words refused", json: """{"title":"Hello"}""");
        await Expect(HttpStatusCode.BadRequest, HttpMethod.Post, test + "?recipient=x", "test alert for someone else refused");
        await Expect(HttpStatusCode.MethodNotAllowed, HttpMethod.Get, test, "reading does not send a test alert");
        using (var stream = await Listen(phone))
        {
            var (code, sent) = await Call(HttpMethod.Post, test);
            var item = await stream.NextAsync();
            Check(code == HttpStatusCode.Created && sent.GetProperty("created").GetBoolean() && item.GetProperty("eventId").GetGuid() == sent.GetProperty("eventId").GetGuid()
                && item.GetProperty("sequence").GetInt64() == sent.GetProperty("sequence").GetInt64() && item.GetProperty("publisher").GetProperty("name").GetString() == "Notify"
                && item.GetProperty("payload").GetProperty("title").GetString() == "Test alert", "test alert arrives");
            Check(await Confirm(phone, item.GetProperty("eventId").GetGuid(), item.GetProperty("generation").GetInt64()), "test alert confirmed like any other");
            var (repeat, same) = await Call(HttpMethod.Post, test);
            Check(repeat == HttpStatusCode.OK && !same.GetProperty("created").GetBoolean() && same.GetProperty("eventId").GetGuid() == sent.GetProperty("eventId").GetGuid(), "asking twice sends one");
        }
        await Gone(phone, "stream closed after the test alert");

        // An alert that is never confirmed ends the stream and arrives again later.
        using (var stream = await Listen(phone))
        {
            var id = await Publish("silent");
            Check((await stream.NextAsync()).GetProperty("eventId").GetGuid() == id && await stream.EndedAsync(), "unconfirmed alert ends the stream");
            using var next = await Listen(phone);
            var item = await next.NextAsync(12);
            Check(item.GetProperty("eventId").GetGuid() == id && item.GetProperty("generation").GetInt64() == 2, "same alert arrives again");
            await Confirm(phone, id, 2);
        }

        // Token and removal
        var clock = Stopwatch.StartNew();
        using (var stream = await Listen(phone, tokenSeconds: 2))
            Check(await stream.EndedAsync() && clock.Elapsed < TimeSpan.FromSeconds(6), "stream ends with its access token");
        using (var stream = await Listen(phone, tokenSeconds: -1)) Check(stream.Response.StatusCode == HttpStatusCode.Unauthorized, "expired token refused");
        using (var stream = await Listen(phone))
        {
            Check((await Call(HttpMethod.Delete, phonePath)).Body.GetProperty("removed").GetBoolean() && !hub.IsConnected(Tenant, Owner, phone)
                && await stream.EndedAsync(2), "removing a device ends its stream");
            await Expect(HttpStatusCode.NotFound, HttpMethod.Get, phonePath + "/stream", "removed device cannot listen");
            await Expect(HttpStatusCode.NotFound, HttpMethod.Put, phonePath, "removed ID cannot return", json: Named("Back"));
            Check((await Call(HttpMethod.Delete, phonePath)).Code == HttpStatusCode.OK, "repeated removal is safe");
        }
        var tablet = await Register("Tablet");
        using (var stream = await Listen(tablet))
        {
            await owner.Store.RevokeDeviceAsync(Tenant, Owner, tablet);
            Check(await stream.EndedAsync(3), "removal through another server ends the stream at the next check");
        }
        for (int i = 0; i < 8; i++) await Register("Device " + i);
        await Expect(HttpStatusCode.Conflict, HttpMethod.Put, $"{Devices}/{Guid.NewGuid()}", "ninth device refused", json: Named("Ninth"));

        // A phone that vanishes without closing, seen as a client that stops reading.
        var last = (await Call(HttpMethod.Get, Devices)).Body.GetProperty("devices")[0].GetProperty("id").GetGuid();
        using (var socket = new TcpClient())
        {
            socket.ReceiveBufferSize = 1024;
            await socket.ConnectAsync(address.Host, address.Port);
            await socket.GetStream().WriteAsync(Encoding.ASCII.GetBytes(
                $"GET {Devices}/{last}/stream HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {tokens["owner"]}\r\n\r\n"));
            for (int i = 0; i < 50 && !hub.IsConnected(Tenant, Owner, last); i++) await Task.Delay(100);
            var id = await Publish("vanished");
            await Gone(last, "a phone that stops answering is dropped");
            using var stream = await Listen(last);
            var item = await stream.NextAsync(12);
            Check(item.GetProperty("eventId").GetGuid() == id && await Confirm(last, id, item.GetProperty("generation").GetInt64()), "and gets the alert after reconnecting");

            clock.Restart();
            await stopWorker.CancelAsync();
            await worker;
            var stopping = app.StopAsync();
            Check(await stream.EndedAsync(5), "shutdown ends open streams");
            await stopping;
            Check(clock.Elapsed < TimeSpan.FromSeconds(8), "shutdown is prompt");
        }
        Console.WriteLine($"DEVICE_HTTP_FIXTURE_PASSED {checks} checks");
    }

    private sealed record EventStream(HttpResponseMessage Response, StreamReader Reader) : IDisposable
    {
        private async Task<string?> LineAsync(int seconds)
        {
            using var limit = new CancellationTokenSource(TimeSpan.FromSeconds(seconds));
            return await Reader.ReadLineAsync(limit.Token);
        }
        public async Task<JsonElement> NextAsync(int seconds = 5)
        {
            var clock = Stopwatch.StartNew();
            string? kind = null;
            while (clock.Elapsed < TimeSpan.FromSeconds(seconds))
            {
                string line = await LineAsync(seconds) ?? throw new Exception("FAIL stream ended early");
                if (line.StartsWith("event: ")) kind = line[7..];
                else if (line.StartsWith("data: "))
                {
                    if (kind != "notification" || await LineAsync(seconds) != "") throw new Exception("FAIL frame");
                    using var json = JsonDocument.Parse(line[6..]);
                    return json.RootElement.Clone();
                }
                else if (line.Length > 0 && line[0] != ':') throw new Exception("FAIL unexpected line");
            }
            throw new Exception("FAIL no event in time");
        }
        public async Task<bool> HeartbeatAsync()
        {
            for (int i = 0; i < 6; i++) if (await LineAsync(3) == ": keep-alive") return true;
            return false;
        }
        public async Task<bool> EndedAsync(int seconds = 8)
        {
            var clock = Stopwatch.StartNew();
            try { while (clock.Elapsed < TimeSpan.FromSeconds(seconds)) if (await LineAsync(seconds) is null) return true; }
            catch (IOException) { return true; }
            catch (OperationCanceledException) { }
            return false;
        }
        public void Dispose() { Reader.Dispose(); Response.Dispose(); }
    }
}
