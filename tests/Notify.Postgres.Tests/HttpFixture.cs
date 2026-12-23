using System.Net;
using System.Net.Http.Headers;
using System.Security.Claims;
using System.Security.Cryptography;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;
using GoreeCloud.Notify.Api;
using GoreeCloud.Notify.Postgres;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;

// Test-only HTTP host. No runtime authentication implementation or fixed credentials ship.
internal static class HttpFixture
{
    internal const string Scheme = "DisposableFixture";
    internal const string Issuer = "https://identity.example.invalid/realms/fixture";
    internal static readonly Guid Tenant = Guid.Parse("00000000-0000-0000-0000-000000000400");
    internal static readonly Guid Recipient = Guid.Parse("00000000-0000-0000-0000-000000000401");
    private static string Token() => Convert.ToHexString(RandomNumberGenerator.GetBytes(32));

    public static async Task RunAsync()
    {
        string password = File.ReadAllText("/fixture-tls/password");
        const string ca = "/fixture-tls/ca.crt";
        await using var pub = await SecureConnection.OpenAdmittedAsync("localhost", 5432, "notify_fixture",
            "fixture_secure_publisher", password, ca, StorageCapability.Publisher, 2);
        await using var read = await SecureConnection.OpenAdmittedAsync("localhost", 5432, "notify_fixture",
            "fixture_secure_reader", password, ca, StorageCapability.Recipient, 2);
        await using var unmapped = await SecureConnection.OpenAdmittedAsync("localhost", 5432, "notify_fixture",
            "fixture_secure_unmapped", password, ca, StorageCapability.Publisher, 2);
        await using var manage = await SecureConnection.OpenAdmittedAsync("localhost", 5432, "notify_fixture",
            "fixture_secure_manager", password, ca, StorageCapability.Recipient, 2);
        await using var remove = await SecureConnection.OpenAdmittedAsync("localhost", 5432, "notify_fixture",
            "fixture_secure_deleter", password, ca, StorageCapability.Recipient, 2);
        var entries = new List<StreamGrant>
        {
            new("publisher", StreamOperation.Publish, Tenant, Recipient, pub),
            new("recipient", StreamOperation.Replay, Tenant, Recipient, read),
            new("recipient", StreamOperation.ManageConsent, Tenant, Recipient, manage),
            new("recipient", StreamOperation.DeleteEvents, Tenant, Recipient, remove),
            new("wrong-scope", StreamOperation.Publish, Guid.Parse("00000000-0000-0000-0000-000000000999"), Recipient, unmapped)
        };
        var authorizer = new IssuerStreamAuthorizer(Issuer, Scheme, entries);
        await ResolverFixture.RunAsync(authorizer, entries, pub, read);
        entries.Clear(); // immutable snapshot must continue to authorize only original grants.

        string pubToken = Token(), readToken = Token(), unknownToken = Token(), wrongScopeToken = Token();
        string foreignToken = Token(), duplicateToken = Token(), emailToken = Token();
        var tokens = new Dictionary<string, string>
        {
            [pubToken] = "publisher", [readToken] = "recipient", [unknownToken] = "unknown",
            [wrongScopeToken] = "wrong-scope", [foreignToken] = "foreign-issuer",
            [duplicateToken] = "duplicate-subject", [emailToken] = "email-only"
        };
        var builder = WebApplication.CreateSlimBuilder();
        builder.Logging.ClearProviders();
        builder.WebHost.ConfigureKestrel(k => { k.Listen(IPAddress.Loopback, 0); k.AddServerHeader = false; });
        builder.Services.AddSingleton(new FixtureTokens(tokens));
        builder.Services.AddSingleton<IStreamAuthorizer>(authorizer);
        // One person makes all these calls within a moment. OperationsFixture tests the limits.
        builder.Services.AddSingleton(new NotifyLimits(new() { ManageConsent = new(200, 20) }));
        builder.Services.AddAuthentication(Scheme).AddScheme<AuthenticationSchemeOptions, FixtureAuth>(Scheme, _ => { });
        builder.Services.AddAuthorization(o => o.AddPolicy(NotifyEndpoints.Policy,
            p => p.AddAuthenticationSchemes(Scheme).RequireAuthenticatedUser()));
        await using var app = builder.Build();
        app.UseAuthentication();
        app.UseAuthorization();
        app.MapNotifyV1();
        await app.StartAsync();
        using var client = new HttpClient { BaseAddress = new Uri(app.Urls.Single()), Timeout = TimeSpan.FromSeconds(20) };
        int checks = 0;
        void Check(bool condition, string label)
        {
            if (!condition) throw new Exception("FAIL " + label);
            checks++;
            Console.WriteLine("PASS " + label);
        }
        async Task<HttpResponseMessage> Send(HttpMethod method, string path, string? token = null,
            string? json = null, string? key = "http-key", string type = "application/json",
            bool chunked = false, bool spoof = false)
        {
            using var request = new HttpRequestMessage(method, path);
            if (token is not null) request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
            if (key is not null) request.Headers.TryAddWithoutValidation("Idempotency-Key", key);
            if (spoof) request.Headers.Add("X-Recipient", Recipient.ToString());
            if (json is not null)
            {
                request.Content = chunked ? new ChunkedContent(json) : new StringContent(json, Encoding.UTF8, type);
                if (chunked) { request.Content.Headers.ContentType = new MediaTypeHeaderValue(type); request.Headers.TransferEncodingChunked = true; }
            }
            return await client.SendAsync(request);
        }
        const string path = "/v1/notifications";
        const string body = """{"topic":"alerts/security","payload":{"body":"HTTP synthetic"}}""";
        async Task Expect(HttpStatusCode code, HttpMethod method, string url, string? token,
            string? json, string label, string? key = "http-key", string type = "application/json",
            bool chunked = false, bool spoof = false)
        {
            using var response = await Send(method, url, token, json, key, type, chunked, spoof);
            string text = await response.Content.ReadAsStringAsync();
            Check(response.StatusCode == code && !text.Contains(password) && !text.Contains(pubToken) &&
                !text.Contains("PostgresException"), label);
        }
        try
        {
            await Expect(HttpStatusCode.Unauthorized, HttpMethod.Post, path, null, body, "anonymous publish denied");
            await Expect(HttpStatusCode.Unauthorized, HttpMethod.Get, path, "invalid", null, "invalid token denied");
            await Expect(HttpStatusCode.Forbidden, HttpMethod.Post, path, unknownToken, body, "authenticated but unmapped denied");
            await Expect(HttpStatusCode.Forbidden, HttpMethod.Post, path, readToken, body, "recipient cannot publish");
            await Expect(HttpStatusCode.Forbidden, HttpMethod.Get, path, pubToken, null, "publisher cannot replay");
            await Expect(HttpStatusCode.Forbidden, HttpMethod.Get, path, unknownToken, null, "unmapped replay denied", spoof: true);
            await Expect(HttpStatusCode.Forbidden, HttpMethod.Post, path, wrongScopeToken, body, "DB denies mismatched trusted scope");
            await Expect(HttpStatusCode.Forbidden, HttpMethod.Post, path, foreignToken, body, "same subject from foreign issuer denied");
            await Expect(HttpStatusCode.Forbidden, HttpMethod.Post, path, duplicateToken, body, "duplicate subject claims denied");
            await Expect(HttpStatusCode.Forbidden, HttpMethod.Post, path, emailToken, body, "email cannot stand in for subject");
            await Expect(HttpStatusCode.BadRequest, HttpMethod.Post, path, pubToken, body, "missing key", key: null);
            await Expect(HttpStatusCode.UnsupportedMediaType, HttpMethod.Post, path, pubToken, body, "wrong media type", type: "text/plain");
            await Expect(HttpStatusCode.BadRequest, HttpMethod.Post, path, pubToken, "{", "malformed JSON");
            await Expect(HttpStatusCode.BadRequest, HttpMethod.Post, path, pubToken,
                """{"topic":"alerts/security","payload":{"a":1,"\u0061":2}}""", "duplicate decoded key rejected");
            await Expect(HttpStatusCode.BadRequest, HttpMethod.Post, path, pubToken,
                """{"topic":"alerts/security","payload":{},"recipient":"spoof"}""", "caller scope field rejected");
            await Expect(HttpStatusCode.BadRequest, HttpMethod.Post, path+"?tenant=spoof", pubToken, body, "caller scope query rejected");
            await Expect(HttpStatusCode.RequestEntityTooLarge, HttpMethod.Post, path, pubToken, new string('x', 20481), "oversized fixed body");
            await Expect(HttpStatusCode.RequestEntityTooLarge, HttpMethod.Post, path, pubToken, new string('x', 20481), "oversized chunked body", chunked: true);
            using var first = await Send(HttpMethod.Post, path, pubToken, body);
            using var created = JsonDocument.Parse(await first.Content.ReadAsStringAsync());
            var eventId = created.RootElement.GetProperty("eventId").GetGuid();
            Check(first.StatusCode == HttpStatusCode.Created && created.RootElement.GetProperty("created").GetBoolean() &&
                first.Headers.CacheControl?.NoStore == true, "HTTP publication created, no-store");
            using var retry = await Send(HttpMethod.Post, path, pubToken, body);
            using var repeated = JsonDocument.Parse(await retry.Content.ReadAsStringAsync());
            Check(retry.StatusCode == HttpStatusCode.OK && repeated.RootElement.GetProperty("eventId").GetGuid() == eventId &&
                !repeated.RootElement.GetProperty("created").GetBoolean(), "HTTP idempotency");
            await Expect(HttpStatusCode.Conflict, HttpMethod.Post, path, pubToken,
                """{"topic":"alerts/security","payload":{"body":"changed"}}""", "HTTP idempotency conflict");
            await Expect(HttpStatusCode.BadRequest, HttpMethod.Get, path+"?after=-1", readToken, null, "negative cursor");
            await Expect(HttpStatusCode.BadRequest, HttpMethod.Get, path+"?limit=101", readToken, null, "page size bound");
            await Expect(HttpStatusCode.BadRequest, HttpMethod.Get, path+"?limit=1&limit=2", readToken, null, "duplicate query rejected");
            await Expect(HttpStatusCode.BadRequest, HttpMethod.Get, path+"?recipient=spoof", readToken, null, "scope query rejected");
            using var replay = await Send(HttpMethod.Get, path+"?after=1&limit=1", readToken, spoof: true);
            using var page = JsonDocument.Parse(await replay.Content.ReadAsStringAsync());
            var items = page.RootElement.GetProperty("events");
            Check(replay.StatusCode == HttpStatusCode.OK && replay.Headers.CacheControl?.NoStore == true &&
                items.GetArrayLength() == 1 && items[0].GetProperty("eventId").GetGuid() == eventId &&
                items[0].GetProperty("publisher").GetProperty("name").GetString() == "Fixture Security" &&
                page.RootElement.GetProperty("nextCursor").GetInt64() == 2, "scoped HTTP replay, cursor and no-store");
            using var empty = await Send(HttpMethod.Get, path+"?after=2&limit=1", readToken);
            using var emptyPage = JsonDocument.Parse(await empty.Content.ReadAsStringAsync());
            Check(empty.StatusCode == HttpStatusCode.OK && emptyPage.RootElement.GetProperty("events").GetArrayLength() == 0 &&
                emptyPage.RootElement.GetProperty("nextCursor").GetInt64() == 2, "empty replay cursor retained");
            await Expect(HttpStatusCode.Unauthorized, HttpMethod.Get, path, null, null, "spoofed header without authentication denied", spoof: true);
            await Expect(HttpStatusCode.NotFound, HttpMethod.Get, "/v2/notifications", readToken, null, "unknown API version denied");
            await Expect(HttpStatusCode.MethodNotAllowed, HttpMethod.Delete, path, readToken, null, "unsupported operation denied");
            await Expect(HttpStatusCode.BadRequest, HttpMethod.Get, path+"?after=9223372036854775808", readToken, null, "cursor overflow rejected");
            await Expect(HttpStatusCode.BadRequest, HttpMethod.Post, path, pubToken,
                """{"topic":"alerts/security","payload":[]}""", "non-object payload rejected");
            await Expect(HttpStatusCode.BadRequest, HttpMethod.Post, path, pubToken,
                """{"topic":"\ud800","payload":{}}""", "invalid text escape in topic is a caller error");
            using var chunk = await Send(HttpMethod.Post, path, pubToken, body, key: "http-chunked", chunked: true);
            Check(chunk.StatusCode == HttpStatusCode.Created, "valid chunked request accepted");
            using var finalReplay = await Send(HttpMethod.Get, path+"?after=2&limit=1", readToken);
            using var finalPage = JsonDocument.Parse(await finalReplay.Content.ReadAsStringAsync());
            Check(finalPage.RootElement.GetProperty("nextCursor").GetInt64() == 3, "invalid requests caused no sequence gaps");
            await ConsentAsync();
            await QuietHoursAsync();
            await DeletionAsync();
            Console.WriteLine($"HTTP_API_FIXTURE_PASSED {checks} checks");
        }
        finally { await app.StopAsync(); }

        async Task DeletionAsync()
        {
            const string url = "/v1/notifications/delete";
            string Ids(params object[] ids) => JsonSerializer.Serialize(new { eventIds = ids });
            async Task<JsonElement> Ok(HttpMethod method, string target, string? token, string? json, HttpStatusCode code, string label, string? key = null)
            {
                using var response = await Send(method, target, token, json, key: key);
                using var parsed = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
                Check(response.StatusCode == code && response.Headers.CacheControl?.NoStore == true, label);
                return parsed.RootElement.Clone();
            }
            async Task Bad(string json, string label, string target = url)
                => await Expect(HttpStatusCode.BadRequest, HttpMethod.Post, target, readToken, json, label);
            var made = await Ok(HttpMethod.Post, path, pubToken, body, HttpStatusCode.Created, "event to delete published", "http-delete");
            var id = made.GetProperty("eventId").GetGuid();
            long sequence = made.GetProperty("sequence").GetInt64();
            await Expect(HttpStatusCode.Unauthorized, HttpMethod.Post, url, null, Ids(id), "anonymous deletion denied");
            await Expect(HttpStatusCode.Forbidden, HttpMethod.Post, url, pubToken, Ids(id), "publisher cannot delete from an inbox");
            await Expect(HttpStatusCode.Forbidden, HttpMethod.Post, url, foreignToken, Ids(id), "foreign issuer cannot delete");
            await Bad(Ids(), "empty deletion rejected");
            await Bad(Ids(Enumerable.Range(0, 101).Select(_ => (object)Guid.NewGuid()).ToArray()), "deletion batch bound");
            await Bad(Ids(id, "not-a-guid"), "deletion ID validated");
            await Bad(Ids(id, 5), "deletion ID must be text");
            await Bad("""{"eventIds":["\ud800"]}""", "invalid text escape in deletion ID");
            await Bad("""{"eventIds":"all"}""", "deletion list required");
            await Bad("""{"eventIds":["00000000-0000-0000-0000-000000000001"],"recipient":"x"}""", "deletion scope field rejected");
            await Bad(Ids(id), "deletion scope query rejected", url + "?recipient=x");
            var kept = await Ok(HttpMethod.Get, path + "?after=" + (sequence - 1), readToken, null, HttpStatusCode.OK, "event kept after refusals");
            Check(kept.GetProperty("events").GetArrayLength() == 1, "refused deletions removed nothing");
            var done = await Ok(HttpMethod.Post, url, readToken, Ids(id, Guid.NewGuid(), id), HttpStatusCode.OK, "own event deleted over HTTP");
            Check(done.GetProperty("deleted").GetInt32() == 1, "deletion counts real deletions only");
            var after = await Ok(HttpMethod.Get, path + "?after=" + (sequence - 1), readToken, null, HttpStatusCode.OK, "inbox after deletion");
            Check(after.GetProperty("events").GetArrayLength() == 0, "deleted event is gone from the inbox");
            var twice = await Ok(HttpMethod.Post, url, readToken, Ids(id), HttpStatusCode.OK, "repeated deletion accepted");
            Check(twice.GetProperty("deleted").GetInt32() == 0, "repeated deletion changes nothing");
            var retry = await Ok(HttpMethod.Post, path, pubToken, body, HttpStatusCode.OK, "publisher retry after deletion", "http-delete");
            Check(retry.GetProperty("eventId").GetGuid() == id && !retry.GetProperty("created").GetBoolean(), "publisher retry looks like an ordinary repeat");
            var still = await Ok(HttpMethod.Get, path + "?after=" + (sequence - 1), readToken, null, HttpStatusCode.OK, "inbox after retry");
            Check(still.GetProperty("events").GetArrayLength() == 0, "publisher retry does not restore the event");
        }

        async Task QuietHoursAsync()
        {
            const string quiet = "/v1/quiet-hours", consents = "/v1/delivery-consents", Off = """{"enabled":false,"start":null,"end":null,"timeZone":null,"quietNow":false}""";
            static string Hours(string start = "22:00", string end = "07:00", string zone = "America/Chicago") =>
                JsonSerializer.Serialize(new { enabled = true, start, end, timeZone = zone });
            static string Clock(int minutes) => DateTime.UtcNow.AddMinutes(minutes).ToString("HH:mm", System.Globalization.CultureInfo.InvariantCulture);
            async Task<string> Ok(HttpMethod method, string url, string? json, string label)
            {
                using var response = await Send(method, url, readToken, json, key: null);
                Check(response.StatusCode == HttpStatusCode.OK && response.Headers.CacheControl?.NoStore == true, label);
                return await response.Content.ReadAsStringAsync();
            }
            await Expect(HttpStatusCode.Unauthorized, HttpMethod.Get, quiet, null, null, "anonymous quiet hours denied");
            await Expect(HttpStatusCode.Unauthorized, HttpMethod.Put, quiet, null, Hours(), "anonymous quiet hours change denied");
            await Expect(HttpStatusCode.Forbidden, HttpMethod.Get, quiet, pubToken, null, "publisher cannot see quiet hours");
            await Expect(HttpStatusCode.Forbidden, HttpMethod.Put, quiet, pubToken, Hours(), "publisher cannot change quiet hours");
            await Expect(HttpStatusCode.Forbidden, HttpMethod.Put, quiet, foreignToken, Hours(), "foreign issuer cannot change quiet hours");
            Check(await Ok(HttpMethod.Get, quiet, null, "quiet hours, no-store") == Off, "quiet hours are off until someone asks");
            using (var set = JsonDocument.Parse(await Ok(HttpMethod.Put, quiet, Hours(Clock(-60), Clock(60), "UTC"), "quiet hours set")))
                Check(set.RootElement.GetProperty("quietNow").GetBoolean(), "quiet at once");
            string night = await Ok(HttpMethod.Put, quiet, Hours(), "quiet hours changed");
            Check(night.StartsWith("""{"enabled":true,"start":"22:00","end":"07:00","timeZone":"America/Chicago","quietNow":""", StringComparison.Ordinal) &&
                await Ok(HttpMethod.Get, quiet, null, "quiet hours read again") == night, "quiet hours come back as they were set");
            foreach (var (json, label) in new[]
            {
                (Hours(end: "22:00"), "empty period"), (Hours("24:00"), "hour 24"), (Hours("7:00"), "short hour"), (Hours("22:00:30"), "seconds"), (Hours(" 22:00"), "padded time"),
                (Hours(zone: "Mars/Base"), "unknown zone"), (Hours(zone: "america/chicago"), "zone in the wrong case"), (Hours(zone: ""), "empty zone"), (Hours(zone: "UTC\0"), "zone with NUL"),
                (Hours(zone: new string('A', 65)), "long zone"), ("""{"enabled":true,"start":"22:00","end":"07:00"}""", "missing zone"),
                ("""{"enabled":true,"start":1320,"end":"07:00","timeZone":"UTC"}""", "numeric time"), ("""{"enabled":false,"start":"22:00","end":"07:00","timeZone":"UTC"}""", "times while off"),
                ("""{"enabled":"true","start":"22:00","end":"07:00","timeZone":"UTC"}""", "text flag"), ("""{"start":"22:00","end":"07:00","timeZone":"UTC"}""", "missing flag"),
                ("""{"enabled":true,"start":"22:00","end":"07:00","timeZone":"UTC","recipient":"x"}""", "extra field"), ("""{"enabled":true,"start":"22:00","end":"07:00","timeZone":"\ud800"}""", "invalid text"),
                ("[]", "no object")
            }) await Expect(HttpStatusCode.BadRequest, HttpMethod.Put, quiet, readToken, json, "quiet hours refused: " + label);
            await Expect(HttpStatusCode.BadRequest, HttpMethod.Get, quiet + "?recipient=x", readToken, null, "quiet hours scope query rejected");
            Check(await Ok(HttpMethod.Get, quiet, null, "quiet hours after refusals") == night, "refused changes change nothing");
            Check(await Ok(HttpMethod.Put, quiet, """{"enabled":false}""", "quiet hours turned off") == Off && await Ok(HttpMethod.Get, quiet, null, "quiet hours gone") == Off, "nothing is kept");

            static string Choice(string rest) => "{\"publisher\":\"00000000-0000-0000-0000-000000000402\",\"topic\":\"alerts/security\"," + rest + "}";
            async Task<(bool Changed, bool During)> Choose(string rest, string label)
            {
                using var answer = JsonDocument.Parse(await Ok(HttpMethod.Put, consents, Choice(rest), label));
                return (answer.RootElement.GetProperty("changed").GetBoolean(), answer.RootElement.GetProperty("duringQuietHours").GetBoolean());
            }
            Check(await Choose("\"enabled\":true,\"duringQuietHours\":true", "source allowed during quiet hours") == (true, true), "choice reported");
            Check(await Choose("\"enabled\":true", "older app repeats its consent") == (false, true), "a request without the choice keeps it");
            using (var all = JsonDocument.Parse(await Ok(HttpMethod.Get, consents, null, "consent list with the choice")))
                Check(all.RootElement.GetProperty("consents")[0].GetProperty("duringQuietHours").GetBoolean() &&
                    !all.RootElement.GetProperty("consents")[1].GetProperty("duringQuietHours").GetBoolean(), "the list shows the choice for each source");
            await Expect(HttpStatusCode.BadRequest, HttpMethod.Put, consents, readToken, Choice("\"enabled\":false,\"duringQuietHours\":true"), "choice without consent rejected");
            await Expect(HttpStatusCode.BadRequest, HttpMethod.Put, consents, readToken, Choice("\"enabled\":true,\"duringQuietHours\":null"), "empty choice rejected");
            Check(await Choose("\"enabled\":true,\"duringQuietHours\":false", "choice withdrawn") == (true, false), "withdrawal reported");
        }

        async Task ConsentAsync()
        {
            const string consents = "/v1/delivery-consents";
            const string publisher = "00000000-0000-0000-0000-000000000402";
            string Change(bool enabled, string id = publisher, string topic = "alerts/security") =>
                JsonSerializer.Serialize(new { publisher = id, topic, enabled });
            async Task<JsonElement> Json(HttpMethod method, string url, string? json, HttpStatusCode code, string label)
            {
                using var response = await Send(method, url, readToken, json, key: null);
                using var parsed = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
                Check(response.StatusCode == code && response.Headers.CacheControl?.NoStore == true, label);
                return parsed.RootElement.Clone();
            }
            async Task Bad(string? json, string label, string url = consents, HttpMethod? method = null)
                => await Expect(HttpStatusCode.BadRequest, method ?? HttpMethod.Put, url, readToken, json, label);
            await Expect(HttpStatusCode.Unauthorized, HttpMethod.Get, consents, null, null, "anonymous consent list denied");
            await Expect(HttpStatusCode.Unauthorized, HttpMethod.Put, consents, null, Change(true), "anonymous consent change denied");
            await Expect(HttpStatusCode.Forbidden, HttpMethod.Put, consents, pubToken, Change(true), "publisher cannot grant itself consent");
            await Expect(HttpStatusCode.Forbidden, HttpMethod.Get, consents, pubToken, null, "publisher cannot list consent");
            await Expect(HttpStatusCode.Forbidden, HttpMethod.Put, consents, foreignToken, Change(true), "foreign issuer cannot change consent");
            var all = await Json(HttpMethod.Get, consents, null, HttpStatusCode.OK, "consent list, no-store");
            var list = all.GetProperty("consents");
            Check(list.GetArrayLength() == 2 && all.GetProperty("nextCursor").ValueKind == JsonValueKind.Null &&
                list[0].GetProperty("publisher").GetProperty("name").GetString() == "Fixture Security" &&
                list[0].GetProperty("enabled").GetBoolean() && list[0].GetProperty("canEnable").GetBoolean(), "consent list names the publisher");
            Check(list[1].GetProperty("publisher").GetProperty("name").ValueKind == JsonValueKind.Null &&
                !list[1].GetProperty("canEnable").GetBoolean() && !list[1].GetProperty("enabled").GetBoolean(), "unnamed publisher cannot be enabled");
            var one = await Json(HttpMethod.Get, consents + "?limit=1", null, HttpStatusCode.OK, "consent page");
            var cursor = one.GetProperty("nextCursor");
            var rest = await Json(HttpMethod.Get, consents + "?limit=1&afterPublisher=" + cursor.GetProperty("afterPublisher").GetString() +
                "&afterTopic=" + Uri.EscapeDataString(cursor.GetProperty("afterTopic").GetString()!), null, HttpStatusCode.OK, "consent next page");
            Check(rest.GetProperty("consents")[0].GetProperty("topic").GetString() == "alerts/unnamed", "consent cursor advances");
            var off = await Json(HttpMethod.Put, consents, Change(false), HttpStatusCode.OK, "consent revoked over HTTP");
            Check(!off.GetProperty("enabled").GetBoolean() && off.GetProperty("changed").GetBoolean() &&
                off.GetProperty("allowSinceUtc").ValueKind == JsonValueKind.Null, "revocation reported");
            var on = await Json(HttpMethod.Put, consents, Change(true), HttpStatusCode.OK, "consent granted over HTTP");
            Check(on.GetProperty("enabled").GetBoolean() && on.GetProperty("changed").GetBoolean() &&
                on.GetProperty("publisher").GetProperty("name").GetString() == "Fixture Security" &&
                Math.Abs((DateTime.UtcNow - on.GetProperty("allowSinceUtc").GetDateTime()).TotalMinutes) < 5, "grant starts now");
            var again = await Json(HttpMethod.Put, consents, Change(true), HttpStatusCode.OK, "repeated grant accepted");
            Check(!again.GetProperty("changed").GetBoolean() && again.GetProperty("allowSinceUtc").GetDateTime() ==
                on.GetProperty("allowSinceUtc").GetDateTime(), "repeated grant keeps its start time");
            var unnamed = await Json(HttpMethod.Put, consents, Change(true, "00000000-0000-0000-0000-000000000403", "alerts/unnamed"),
                HttpStatusCode.NotFound, "unnamed publisher refused");
            var unknown = await Json(HttpMethod.Put, consents, Change(true, "00000000-0000-0000-0000-000000000499"),
                HttpStatusCode.NotFound, "unknown publisher refused");
            Check(unnamed.GetRawText() == unknown.GetRawText(), "refusals are indistinguishable");
            await Bad(Change(true, topic: "alerts//security"), "consent topic validated");
            await Bad("""{"publisher":"00000000-0000-0000-0000-000000000402","topic":"\ud800","enabled":true}""", "invalid text escape in consent topic");
            await Bad(Change(true, "not-a-guid"), "consent publisher validated");
            await Bad("""{"publisher":"00000000-0000-0000-0000-000000000402","topic":"alerts/security","enabled":"true"}""", "consent flag must be boolean");
            await Bad("""{"publisher":"00000000-0000-0000-0000-000000000402","topic":"alerts/security","enabled":true,"recipient":"x"}""", "consent scope field rejected");
            await Bad("""{"publisher":"00000000-0000-0000-0000-000000000402","topic":"alerts/security","enabled":false,"en\u0061bled":true}""", "duplicate consent flag rejected");
            await Bad(Change(true), "consent scope query rejected", consents + "?recipient=x");
            await Bad(null, "half consent cursor rejected", consents + "?afterTopic=alerts", HttpMethod.Get);
            await Bad(null, "consent page bound", consents + "?limit=0", HttpMethod.Get);
            await Expect(HttpStatusCode.RequestEntityTooLarge, HttpMethod.Put, consents, readToken, new string('x', 20481), "oversized consent body");
            await Expect(HttpStatusCode.UnsupportedMediaType, HttpMethod.Put, consents, readToken, Change(true), "consent media type", type: "text/plain");
        }
    }

    private sealed class ChunkedContent(string body) : HttpContent
    {
        protected override bool TryComputeLength(out long length) { length = 0; return false; }
        protected override Task SerializeToStreamAsync(Stream stream, TransportContext? context)
            => stream.WriteAsync(Encoding.UTF8.GetBytes(body)).AsTask();
    }
}

internal sealed record FixtureTokens(IReadOnlyDictionary<string,string> Tokens);
internal sealed class FixtureAuth(IOptionsMonitor<AuthenticationSchemeOptions> options, ILoggerFactory logger,
    UrlEncoder encoder, FixtureTokens tokens) : AuthenticationHandler<AuthenticationSchemeOptions>(options, logger, encoder)
{
    protected override Task<AuthenticateResult> HandleAuthenticateAsync()
    {
        if (!Request.Headers.TryGetValue("Authorization", out var value) || value.Count != 1 ||
            !AuthenticationHeaderValue.TryParse(value[0], out var header) || header.Scheme != "Bearer" ||
            header.Parameter is null || !tokens.Tokens.TryGetValue(header.Parameter, out var subject))
            return Task.FromResult(AuthenticateResult.Fail("fixture unauthorized"));
        var claims = new List<Claim> { new("iss", subject == "foreign-issuer"
            ? "https://foreign.example.invalid/realms/fixture" : HttpFixture.Issuer) };
        if (subject == "email-only") claims.Add(new Claim(ClaimTypes.Email, "publisher"));
        else if (subject == "duplicate-subject") { claims.Add(new("sub", "publisher")); claims.Add(new("sub", "publisher")); }
        else claims.Add(new("sub", subject == "foreign-issuer" ? "publisher" : subject));
        // Always the right permission and caller type, so that each refusal here still comes from the
        // authorizer or the database. IdentityApiFixture tests permissions and caller types.
        bool publishing = HttpMethods.IsPost(Request.Method) && Request.Path == "/v1/notifications";
        claims.Add(new(NotifyPermissions.CallerClaim, publishing ? NotifyPermissions.Service : NotifyPermissions.Person));
        claims.Add(new(NotifyPermissions.ScopeClaim, string.Join(' ', Enum.GetValues<StreamOperation>().Select(o => NotifyPermissions.Required(o).Scope))));
        var principal = new ClaimsPrincipal(new ClaimsIdentity(claims, HttpFixture.Scheme));
        // Like a token validator that reports when the access token ends.
        var properties = new AuthenticationProperties();
        if (Request.Headers.TryGetValue("X-Fixture-Token-Seconds", out var seconds))
            properties.ExpiresUtc = DateTimeOffset.UtcNow.AddSeconds(int.Parse(seconds.ToString()));
        return Task.FromResult(AuthenticateResult.Success(new AuthenticationTicket(principal, properties, HttpFixture.Scheme)));
    }
}
