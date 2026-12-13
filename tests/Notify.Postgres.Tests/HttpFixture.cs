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
        var entries = new List<StreamGrant>
        {
            new("publisher", StreamOperation.Publish, Tenant, Recipient, pub),
            new("recipient", StreamOperation.Replay, Tenant, Recipient, read),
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
            using var chunk = await Send(HttpMethod.Post, path, pubToken, body, key: "http-chunked", chunked: true);
            Check(chunk.StatusCode == HttpStatusCode.Created, "valid chunked request accepted");
            using var finalReplay = await Send(HttpMethod.Get, path+"?after=2&limit=1", readToken);
            using var finalPage = JsonDocument.Parse(await finalReplay.Content.ReadAsStringAsync());
            Check(finalPage.RootElement.GetProperty("nextCursor").GetInt64() == 3, "invalid requests caused no sequence gaps");
            Console.WriteLine($"HTTP_API_FIXTURE_PASSED {checks} checks");
        }
        finally { await app.StopAsync(); }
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
        var principal = new ClaimsPrincipal(new ClaimsIdentity(claims, HttpFixture.Scheme));
        return Task.FromResult(AuthenticateResult.Success(new AuthenticationTicket(principal, HttpFixture.Scheme)));
    }
}
