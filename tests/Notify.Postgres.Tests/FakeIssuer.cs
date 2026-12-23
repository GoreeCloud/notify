using System.Net;
using System.Net.Http.Headers;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using GoreeCloud.Notify.Api;
using GoreeCloud.Notify.Identity;
using Microsoft.IdentityModel.Tokens;

internal sealed class FakeClock : TimeProvider
{
    public DateTimeOffset Now = DateTimeOffset.FromUnixTimeSeconds(1_800_000_000);
    public override DateTimeOffset GetUtcNow() => Now;
    public override long TimestampFrequency => TimeSpan.TicksPerSecond;
    public override long GetTimestamp() => Now.UtcTicks;
}

/// <summary>Test-only issuer that answers in memory. It signs with throwaway keys, also wrongly on request.</summary>
internal sealed class FakeIssuer : HttpMessageHandler
{
    internal const string Issuer = "https://identity.example.invalid/realms/space", Person = "notify-app", Service = "relay-worker";
    internal readonly string Secret = "s+/%:" + Convert.ToHexString(RandomNumberGenerator.GetBytes(24));
    internal readonly RSA Key = RSA.Create(2048);
    internal readonly HashSet<string> Ended = [];
    internal JsonArray Keys;
    internal JsonObject Metadata = new()
    {
        ["issuer"] = Issuer, ["jwks_uri"] = Issuer + "/protocol/openid-connect/certs",
        ["introspection_endpoint"] = Issuer + "/protocol/openid-connect/token/introspect"
    };
    internal Func<JsonObject, JsonNode?> Answer = live => live;
    internal Func<string, HttpResponseMessage?> Override = _ => null;
    internal Task Hold = Task.CompletedTask;
    internal int KeyRequests, Introspections;
    internal readonly FakeClock Clock = new();

    public FakeIssuer() => Keys = [Jwk(Key, "key-1")];

    internal static JsonObject Jwk(RSA key, string kid, string use = "sig", string alg = "RS256")
    {
        var p = key.ExportParameters(false);
        return new() { ["kty"] = "RSA", ["kid"] = kid, ["use"] = use, ["alg"] = alg, ["n"] = Base64UrlEncoder.Encode(p.Modulus!), ["e"] = Base64UrlEncoder.Encode(p.Exponent!) };
    }

    /// <summary>Public half of the key that this issuer knows. Then it refuses the shared secret.</summary>
    internal ECDsa? ClientKey;
    internal readonly List<JsonObject> Proofs = [];
    private readonly HashSet<string> used = [];

    // What the engine checks: the signature, the type, the key ID, both names, one issuer, a short life and one use.
    private bool Proven(Dictionary<string, string> form)
    {
        if (form.GetValueOrDefault("client_assertion_type") != "urn:ietf:params:oauth:client-assertion-type:jwt-bearer" || form.GetValueOrDefault("client_assertion")?.Split('.') is not { Length: 3 } parts) return false;
        var header = JsonNode.Parse(Base64UrlEncoder.Decode(parts[0]))!.AsObject();
        var claims = JsonNode.Parse(Base64UrlEncoder.Decode(parts[1]))!.AsObject();
        var point = ClientKey!.ExportParameters(false).Q;
        string id = Base64UrlEncoder.Encode(SHA256.HashData(Encoding.ASCII.GetBytes($$"""{"crv":"P-256","kty":"EC","x":"{{Base64UrlEncoder.Encode(point.X)}}","y":"{{Base64UrlEncoder.Encode(point.Y)}}"}""")));
        long now = Clock.Now.ToUnixTimeSeconds(), issued = (long)claims["iat"]!, expires = (long)claims["exp"]!;
        lock (Proofs)
        {
            Proofs.Add(claims);
            return (string?)header["alg"] == "ES256" && (string?)header["kid"] == id && (string?)claims["iss"] == "notify-api" && (string?)claims["sub"] == "notify-api" &&
                claims["aud"] is JsonValue audience && (string?)audience == Issuer && issued == now && expires > now && expires - issued <= 60 && used.Add((string)claims["jti"]!) &&
                ClientKey.VerifyData(Encoding.ASCII.GetBytes(parts[0] + "." + parts[1]), Base64UrlEncoder.DecodeBytes(parts[2]), HashAlgorithmName.SHA256);
        }
    }

    internal AccessTokenOptions Options(TimeSpan? cache = null, TimeSpan? cooldown = null, CallRate? checks = null, int atOnce = 64, string? keyPath = null) => new()
    {
        Issuer = Issuer, ApiSecret = keyPath is null ? Secret : null, ApiKeyPath = keyPath, Handler = this, Clock = Clock,
        Callers = new Dictionary<string, CallerType> { [Person] = CallerType.Person, [Service] = CallerType.Service },
        CallerChecks = checks ?? new(400, 40), MaxConcurrentChecks = atOnce,
        KeyCache = cache ?? AccessTokenVerifier.MaxKeyCache, KeyCooldown = cooldown ?? AccessTokenVerifier.MaxKeyCooldown
    };

    internal JsonObject Claims(string client = Person, string scope = "notify.inbox.read", string? subject = null)
    {
        long now = Clock.Now.ToUnixTimeSeconds();
        var claims = new JsonObject
        {
            ["iss"] = Issuer, ["sub"] = subject ?? client + "-subject", ["aud"] = "notify-api", ["iat"] = now, ["exp"] = now + 300,
            ["jti"] = Guid.NewGuid().ToString(), ["client_id"] = client, ["azp"] = client, ["scope"] = scope
        };
        if (client != Service) claims["auth_time"] = now - 60;
        return claims;
    }

    internal static JsonObject Header() => new() { ["alg"] = "RS256", ["typ"] = "at+jwt", ["kid"] = "key-1" };

    internal string Sign(string header, string payload, Func<byte[], byte[]>? signer = null)
    {
        string text = Base64UrlEncoder.Encode(header) + "." + Base64UrlEncoder.Encode(payload);
        var bytes = Encoding.ASCII.GetBytes(text);
        return text + "." + Base64UrlEncoder.Encode(signer is null ? Key.SignData(bytes, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1) : signer(bytes));
    }

    internal string Token(JsonObject? claims = null, Action<JsonObject>? change = null, Action<JsonObject>? header = null, Func<byte[], byte[]>? signer = null)
    {
        claims ??= Claims();
        change?.Invoke(claims);
        var head = Header();
        header?.Invoke(head);
        return Sign(head.ToJsonString(), claims.ToJsonString(), signer);
    }

    protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
    {
        string address = request.RequestUri!.AbsoluteUri;
        if (address.EndsWith("/certs", StringComparison.Ordinal)) Interlocked.Increment(ref KeyRequests);
        if (address.EndsWith("/introspect", StringComparison.Ordinal)) Interlocked.Increment(ref Introspections);
        if (Override(address) is { } other) return other;
        if (address.EndsWith("/introspect", StringComparison.Ordinal)) await Hold.WaitAsync(cancellationToken);
        if (address == Issuer + "/.well-known/openid-configuration") return Json(Metadata);
        if (address == Issuer + "/protocol/openid-connect/certs") return Json(new JsonObject { ["keys"] = Keys.DeepClone() });
        if (address != Issuer + "/protocol/openid-connect/token/introspect" || request.Method != HttpMethod.Post) return new(HttpStatusCode.NotFound);
        var form = (await request.Content!.ReadAsStringAsync(cancellationToken)).Split('&').Select(p => p.Split('=')).ToDictionary(p => p[0], p => Uri.UnescapeDataString(p[1]));
        string expected = Convert.ToBase64String(Encoding.ASCII.GetBytes("notify-api:" + Uri.EscapeDataString(Secret)));
        if (ClientKey is not null ? request.Headers.Authorization is not null || !Proven(form)
            : request.Headers.Authorization is not { Scheme: "Basic" } given || given.Parameter != expected) return new(HttpStatusCode.Unauthorized);
        string token = form["token"];
        if (form["token_type_hint"] != "access_token" || Ended.Contains(token)) return Json(new JsonObject { ["active"] = false });
        var live = JsonNode.Parse(Base64UrlEncoder.Decode(token.Split('.')[1]))!.AsObject();
        live["active"] = true;
        return Json(Answer(live));
    }

    internal static HttpResponseMessage Json(JsonNode? body, HttpStatusCode code = HttpStatusCode.OK)
        => new(code) { Content = new StringContent(body?.ToJsonString() ?? "null", Encoding.UTF8, new MediaTypeHeaderValue("application/json")) };
}
