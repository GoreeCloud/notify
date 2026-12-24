using System.Collections.Frozen;
using System.Net.Http.Headers;
using System.Net.Security;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using System.Threading.RateLimiting;
using GoreeCloud.Notify.Api;
using Microsoft.IdentityModel.JsonWebTokens;
using Microsoft.IdentityModel.Tokens;

namespace GoreeCloud.Notify.Identity;

public enum CallerType { Person, Service }
public enum AccessFailure { InvalidToken, InsufficientScope, Unavailable, RateLimited }

/// <summary>Reason is for the service's own log. It never contains token data.</summary>
public sealed class AccessTokenException(AccessFailure failure, string reason) : Exception("Access token refused: " + reason)
{
    public AccessFailure Failure { get; } = failure;
    public string Reason { get; } = reason;
}

/// <summary>Who is calling, and what they were allowed to ask for. Not a decision about any resource.</summary>
public sealed record AccessPrincipal(string Issuer, string Subject, string ClientId, CallerType Caller,
    IReadOnlyList<string> Scopes, string TokenId, DateTimeOffset ExpiresUtc);

/// <summary>Trusted host configuration. There are no defaults for the issuer, secret or callers.</summary>
public sealed class AccessTokenOptions
{
    /// <summary>The exact issuer of one Identity Space. Never taken from a token.</summary>
    public required string Issuer { get; init; }
    /// <summary>File with Notify's own key, used only to ask Identity about tokens. Preferred. Name this or ApiSecret, not both.</summary>
    public string? ApiKeyPath { get; init; }
    /// <summary>Shared secret of the receiving client notify-api, for an Identity where it is not registered with a key.</summary>
    public string? ApiSecret { get; init; }
    /// <summary>Every client that may call, and whether people or a service use it.</summary>
    public required IReadOnlyDictionary<string, CallerType> Callers { get; init; }
    /// <summary>Optional PEM file. When set, only these certificates are trusted for the issuer.</summary>
    public string? RootCertificatePath { get; init; }
    /// <summary>How often Identity is asked about one person's or service's tokens. Above it, Notify refuses without asking.</summary>
    public CallRate CallerChecks { get; init; } = new(400, 40);
    /// <summary>Questions to Identity at the same time, for everyone together.</summary>
    public int MaxConcurrentChecks { get; init; } = 64;

    internal string Audience { get; init; } = "notify-api";
    internal TimeSpan KeyCache { get; init; } = AccessTokenVerifier.MaxKeyCache;
    internal TimeSpan KeyCooldown { get; init; } = AccessTokenVerifier.MaxKeyCooldown;
    internal TimeProvider Clock { get; init; } = TimeProvider.System;
    internal HttpMessageHandler? Handler { get; init; }
}

/// <summary>
/// Applies GoreeCloud Identity's access-token profile (identity/docs/SERVICE-ACCESS-TOKENS.md).
/// Every check is online: Notify handles personal data and writes, for which the profile requires
/// asking Identity each time. If Identity cannot answer, the call is refused.
/// Microsoft.IdentityModel does all signature work.
/// </summary>
public sealed class AccessTokenVerifier : IDisposable
{
    internal static readonly TimeSpan MaxKeyCache = TimeSpan.FromSeconds(300);
    internal static readonly TimeSpan MaxKeyCooldown = TimeSpan.FromSeconds(30);
    private const int MaxLifetimeSeconds = 300, ToleranceSeconds = 5, MaxTokenBytes = 8192, MaxAnswerBytes = 256 * 1024;
    private static readonly TimeSpan Timeout = TimeSpan.FromSeconds(5);
    private static readonly JsonDocumentOptions Strict = new() { AllowDuplicateProperties = false, MaxDepth = 16 };
    private static readonly JsonWebTokenHandler Tokens = new() { MapInboundClaims = false, MaximumTokenSizeInBytes = MaxTokenBytes };

    private readonly string issuer, audience;
    private readonly FrozenDictionary<string, CallerType> callers;
    private readonly AuthenticationHeaderValue? credential;
    private readonly ClientKey? key;
    private readonly HttpClient http;
    private readonly Uri keysAddress, introspectionAddress;
    private readonly TimeSpan keyCache, keyCooldown;
    private readonly TimeProvider clock;
    private readonly PartitionedRateLimiter<string> callerChecks;
    private readonly ConcurrencyLimiter checks;
    private readonly Lock gate = new();
    private KeySet? current;
    private Task<KeySet>? refresh;
    private long lastRefresh;

    private sealed record KeySet(FrozenDictionary<string, JsonWebKey> Keys, long FetchedAt);

    private AccessTokenVerifier(AccessTokenOptions options, FrozenDictionary<string, CallerType> callers, HttpClient http, Uri keys, Uri introspection, ClientKey? key)
    {
        this.key = key;
        (issuer, audience, this.callers, this.http, keysAddress, introspectionAddress) = (options.Issuer, options.Audience, callers, http, keys, introspection);
        (keyCache, keyCooldown, clock) = (options.KeyCache, options.KeyCooldown, options.Clock);
        callerChecks = CallRate.PerKey<string>(_ => options.CallerChecks);
        checks = new(new ConcurrencyLimiterOptions { PermitLimit = options.MaxConcurrentChecks, QueueLimit = 0 });
        // RFC 6749: both parts are form-encoded before they are joined.
        if (options.ApiSecret is not null) credential = new("Basic", Convert.ToBase64String(Encoding.ASCII.GetBytes(
            Uri.EscapeDataString(audience) + ":" + Uri.EscapeDataString(options.ApiSecret))));
    }

    /// <summary>Checks the configuration, then reads the issuer's own metadata once. Throws ArgumentException for
    /// unusable configuration and AccessTokenException (Unavailable) when Identity does not answer correctly.</summary>
    public static async Task<AccessTokenVerifier> ConnectAsync(AccessTokenOptions options, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(options);
        if (!ValidIssuer(options.Issuer)) throw Unusable("issuer");
        if (options.ApiKeyPath is null == options.ApiSecret is null) throw Unusable("a key or a secret is needed, not both");
        if (options.ApiSecret is not null && !ValidText(options.ApiSecret, 1024)) throw Unusable("secret");
        if (options.Callers is not { Count: >= 1 and <= 256 } || options.Callers.Any(c => !ValidText(c.Key, 256) || !Enum.IsDefined(c.Value))) throw Unusable("callers");
        if (options.KeyCache <= TimeSpan.Zero || options.KeyCache > MaxKeyCache || options.KeyCooldown <= TimeSpan.Zero || options.KeyCooldown > MaxKeyCooldown) throw Unusable("key cache");
        if (options.CallerChecks is not { Valid: true } || options.MaxConcurrentChecks is < 1 or > 10_000) throw Unusable("limits");
        var callers = options.Callers.ToFrozenDictionary(StringComparer.Ordinal);
        var key = options.ApiKeyPath is null ? null : ClientKey.Load(options.ApiKeyPath);
        HttpClient? http = null;
        try
        {
            http = new HttpClient(options.Handler ?? Transport(options.RootCertificatePath)) { Timeout = Timeout, MaxResponseContentBufferSize = MaxAnswerBytes };
            using var metadata = await Fetch(http, new Uri(options.Issuer + "/.well-known/openid-configuration"), "metadata", cancellationToken).ConfigureAwait(false);
            if (Text(metadata.RootElement, "issuer") != options.Issuer) throw Down("metadata_issuer");
            Uri Endpoint(string name) => Text(metadata.RootElement, name) is { } value && value.StartsWith(options.Issuer + "/", StringComparison.Ordinal) &&
                Uri.TryCreate(value, UriKind.Absolute, out var uri) && uri.AbsoluteUri.StartsWith(options.Issuer + "/", StringComparison.Ordinal) && uri.Fragment.Length == 0
                    ? uri : throw Down("metadata_endpoint");
            return new AccessTokenVerifier(options, callers, http, Endpoint("jwks_uri"), Endpoint("introspection_endpoint"), key);
        }
        catch { http?.Dispose(); key?.Dispose(); throw; }
    }

    /// <summary>Accepts a live token for this service that names the required permission, or throws AccessTokenException.</summary>
    public async Task<AccessPrincipal> VerifyAsync(string? token, string? requiredScope = null, CancellationToken cancellationToken = default)
    {
        var principal = await VerifyOfflineAsync(token, requiredScope, cancellationToken).ConfigureAwait(false);
        // Only a proven caller has a budget here, so nobody can use up someone else's.
        using var budget = callerChecks.AttemptAcquire(principal.Subject);
        if (!budget.IsAcquired) throw new AccessTokenException(AccessFailure.RateLimited, "caller_rate");
        using var slot = checks.AttemptAcquire();
        if (!slot.IsAcquired) throw Down("busy");
        var form = new List<KeyValuePair<string, string?>> { new("token", token), new("token_type_hint", "access_token") };
        // A new proof for each question, because Identity takes each one only once.
        if (key is not null) form.AddRange([new("client_assertion_type", ClientKey.AssertionType), new("client_assertion", key.Proof(audience, issuer, clock.GetUtcNow()))]);
        using var request = new HttpRequestMessage(HttpMethod.Post, introspectionAddress) { Content = new FormUrlEncodedContent(form) };
        request.Headers.Authorization = credential;
        using var answer = await Fetch(http, request, "introspection", cancellationToken).ConfigureAwait(false);
        var live = answer.RootElement;
        if (!live.TryGetProperty("active", out var active) || active.ValueKind != JsonValueKind.True) throw Bad("inactive");
        if (Text(live, "iss") != issuer || Text(live, "sub") != principal.Subject || Text(live, "client_id") != principal.ClientId ||
            Text(live, "jti") != principal.TokenId) throw Bad("introspection_mismatch");
        // Identity may have reduced the permissions since it issued the token.
        var remaining = (Text(live, "scope") ?? "").Split(' ', StringSplitOptions.RemoveEmptyEntries);
        if (requiredScope is not null && !remaining.Contains(requiredScope, StringComparer.Ordinal)) throw new AccessTokenException(AccessFailure.InsufficientScope, "scope");
        return principal with { Scopes = principal.Scopes.Intersect(remaining, StringComparer.Ordinal).ToArray() };
    }

    /// <summary>Signature and claims only. Cannot see a revoked token, so it is not public.</summary>
    internal async Task<AccessPrincipal> VerifyOfflineAsync(string? token, string? requiredScope, CancellationToken cancellationToken)
    {
        if (requiredScope is not null && !ValidText(requiredScope, 256)) throw new ArgumentException("One permission must be named.", nameof(requiredScope));
        if (token is not { Length: > 0 and <= MaxTokenBytes }) throw Bad("size");
        JsonWebToken parsed;
        JsonDocument? payload = null;
        try
        {
            try
            {
                // The decoder forgives spaces and other stray characters. A token has none.
                if (token.Any(c => !char.IsAsciiLetterOrDigit(c) && c is not ('-' or '_' or '.')) || token.Count(c => c == '.') != 2) throw Bad("format");
                using var header = JsonDocument.Parse(Base64UrlEncoder.DecodeBytes(token[..token.IndexOf('.')]), Strict);
                if (Text(header.RootElement, "alg") != SecurityAlgorithms.RsaSha256) throw Bad("algorithm");
                if (Text(header.RootElement, "typ") != "at+jwt") throw Bad("type");
                // No critical extension is defined for this profile, so none can be honoured.
                if (header.RootElement.TryGetProperty("crit", out _)) throw Bad("critical_header");
                parsed = Tokens.ReadJsonWebToken(token);
                payload = JsonDocument.Parse(Base64UrlEncoder.DecodeBytes(parsed.EncodedPayload), Strict);
                if (payload.RootElement.ValueKind != JsonValueKind.Object || string.IsNullOrEmpty(parsed.Kid)) throw Bad("format");
            }
            catch (Exception e) when (e is JsonException or ArgumentException or FormatException or InvalidOperationException or SecurityTokenException) { throw Bad("format"); }

            var claims = payload.RootElement;
            // Not yet trusted, but enough to refuse another Space without asking for keys.
            if (Text(claims, "iss") != issuer) throw Bad("issuer");
            var key = await KeyAsync(parsed.Kid, cancellationToken).ConfigureAwait(false) ?? throw Bad("key");
            var result = await Tokens.ValidateTokenAsync(token, new TokenValidationParameters
            {
                ValidAlgorithms = [SecurityAlgorithms.RsaSha256], ValidTypes = ["at+jwt"], ValidIssuer = issuer, ValidAudience = audience,
                IssuerSigningKey = key, TryAllIssuerSigningKeys = false, RequireSignedTokens = true, RequireExpirationTime = true, RequireAudience = true,
                LifetimeValidator = (_, _, _, _) => true // Checked below, with the exact profile limits.
            }).ConfigureAwait(false);
            if (!result.IsValid)
                throw Bad(result.Exception switch
                {
                    SecurityTokenInvalidAudienceException => "audience",
                    SecurityTokenInvalidSignatureException or SecurityTokenSignatureKeyNotFoundException => "signature",
                    _ => "format"
                });
            return Check(claims, requiredScope);
        }
        finally { payload?.Dispose(); }
    }

    private AccessPrincipal Check(JsonElement claims, string? requiredScope)
    {
        // The library accepts a list that merely contains the audience. One token serves one service.
        if (claims.GetProperty("aud") is { ValueKind: JsonValueKind.Array } list && list.GetArrayLength() != 1) throw Bad("several_audiences");
        if (Number(claims, "exp") is not { } expires || Number(claims, "iat") is not { } issued) throw Bad("claims");
        long now = clock.GetUtcNow().ToUnixTimeSeconds();
        if (now >= expires + ToleranceSeconds || now - issued > MaxLifetimeSeconds + ToleranceSeconds) throw Bad("expired");
        if (issued > now + ToleranceSeconds || (claims.TryGetProperty("nbf", out _) && !(Number(claims, "nbf") <= now + ToleranceSeconds))) throw Bad("not_yet_valid");
        if (expires <= issued || expires - issued > MaxLifetimeSeconds) throw Bad("lifetime");
        if (Text(claims, "sub") is not { Length: > 0 } subject || Text(claims, "jti") is not { Length: > 0 } id ||
            Text(claims, "scope") is not { Length: > 0 } scope || Text(claims, "client_id") is not { Length: > 0 } client) throw Bad("claims");
        // Bound and delegated tokens need extra checks that the profile does not define yet.
        if (claims.TryGetProperty("cnf", out _)) throw Bad("sender_constrained");
        if (claims.TryGetProperty("act", out _) || claims.TryGetProperty("may_act", out _)) throw Bad("delegated");
        if (Text(claims, "azp") != client) throw Bad("client_mismatch");
        if (!callers.TryGetValue(client, out var listed)) throw Bad("unregistered_client");
        // Only a person's sign-in has an authentication time.
        if ((Number(claims, "auth_time") is null ? CallerType.Service : CallerType.Person) != listed) throw Bad("caller_type");
        var scopes = scope.Split(' ', StringSplitOptions.RemoveEmptyEntries);
        if (requiredScope is not null && !scopes.Contains(requiredScope, StringComparer.Ordinal)) throw new AccessTokenException(AccessFailure.InsufficientScope, "scope");
        return new AccessPrincipal(issuer, subject, client, listed, scopes, id, DateTimeOffset.FromUnixTimeSeconds(expires));
    }

    // A key set is used for at most the cache time and never after that, also when Identity is down.
    // An unknown key ID causes at most one refresh per cooldown, so made-up tokens cannot flood Identity.
    private async Task<JsonWebKey?> KeyAsync(string id, CancellationToken cancellationToken)
    {
        Task<KeySet> pending;
        lock (gate)
        {
            bool fresh = current is not null && clock.GetElapsedTime(current.FetchedAt) < keyCache;
            if (fresh && current!.Keys.TryGetValue(id, out var known)) return known;
            if (refresh is null && fresh && clock.GetElapsedTime(lastRefresh) < keyCooldown) return null;
            if (refresh is null) { lastRefresh = clock.GetTimestamp(); refresh = LoadKeysAsync(); }
            pending = refresh;
        }
        // One caller leaving must not cancel the download that others wait for.
        var loaded = await pending.WaitAsync(cancellationToken).ConfigureAwait(false);
        return loaded.Keys.GetValueOrDefault(id);
    }

    private async Task<KeySet> LoadKeysAsync()
    {
        await Task.Yield(); // Never run under the caller's lock.
        try
        {
            long at = clock.GetTimestamp();
            using var answer = await Fetch(http, keysAddress, "keys", CancellationToken.None).ConfigureAwait(false);
            var keys = new Dictionary<string, JsonWebKey>(StringComparer.Ordinal);
            try
            {
                foreach (var key in new JsonWebKeySet(answer.RootElement.GetRawText()).Keys)
                {
                    if (key.Kty != JsonWebAlgorithmsKeyTypes.RSA || (!string.IsNullOrEmpty(key.Use) && key.Use != "sig") ||
                        (!string.IsNullOrEmpty(key.Alg) && key.Alg != SecurityAlgorithms.RsaSha256) || key.HasPrivateKey) continue;
                    if (string.IsNullOrEmpty(key.Kid) || key.KeySize < 2048 || !keys.TryAdd(key.Kid, key)) throw Down("keys");
                }
            }
            catch (Exception e) when (e is ArgumentException or FormatException or JsonException) { throw Down("keys"); }
            var set = new KeySet(keys.ToFrozenDictionary(StringComparer.Ordinal), at);
            lock (gate) current = set;
            return set;
        }
        finally { lock (gate) refresh = null; }
    }

    private static Task<JsonDocument> Fetch(HttpClient http, Uri address, string what, CancellationToken ct)
        => Fetch(http, new HttpRequestMessage(HttpMethod.Get, address), what, ct);

    // Any answer other than one well-formed JSON object is an outage. It never becomes an acceptance.
    private static async Task<JsonDocument> Fetch(HttpClient http, HttpRequestMessage request, string what, CancellationToken ct)
    {
        using (request)
        try
        {
            request.Headers.Accept.Add(new("application/json"));
            using var response = await http.SendAsync(request, ct).ConfigureAwait(false);
            if (response.StatusCode != System.Net.HttpStatusCode.OK) throw Down(what);
            var document = JsonDocument.Parse(await response.Content.ReadAsByteArrayAsync(ct).ConfigureAwait(false), Strict);
            if (document.RootElement.ValueKind == JsonValueKind.Object) return document;
            document.Dispose();
            throw Down(what);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (Exception e) when (e is HttpRequestException or OperationCanceledException or JsonException or IOException) { throw Down(what); }
    }

    private static SocketsHttpHandler Transport(string? rootPath)
    {
        var handler = new SocketsHttpHandler { AllowAutoRedirect = false, UseCookies = false, UseProxy = false, ConnectTimeout = Timeout, PooledConnectionLifetime = TimeSpan.FromMinutes(5) };
        if (rootPath is null) return handler;
        var roots = new X509Certificate2Collection();
        try { if (!Path.IsPathFullyQualified(rootPath)) throw Unusable("root certificate"); roots.ImportFromPemFile(rootPath); }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or System.Security.Cryptography.CryptographicException) { throw Unusable("root certificate"); }
        if (roots.Count == 0) throw Unusable("root certificate");
        var policy = new X509ChainPolicy { TrustMode = X509ChainTrustMode.CustomRootTrust, RevocationMode = X509RevocationMode.NoCheck };
        policy.CustomTrustStore.AddRange(roots);
        handler.SslOptions = new SslClientAuthenticationOptions { CertificateChainPolicy = policy };
        return handler;
    }

    private static AccessTokenException Bad(string reason) => new(AccessFailure.InvalidToken, reason);
    private static AccessTokenException Down(string what) => new(AccessFailure.Unavailable, what);
    private static ArgumentException Unusable(string what) => new("Unusable Notify sign-in configuration: " + what + ".");
    private static bool ValidText(string? value, int max) => value is { Length: > 0 } && value.Length <= max &&
        !value.Any(c => char.IsControl(c) || char.IsWhiteSpace(c) || char.IsSurrogate(c));
    private static bool ValidIssuer(string? value) => ValidText(value, 2048) && !value!.EndsWith('/') && !value.Contains('\\') &&
        Uri.TryCreate(value, UriKind.Absolute, out var uri) && uri.Scheme == Uri.UriSchemeHttps && uri.Host.Length > 0 &&
        uri.UserInfo.Length == 0 && uri.Query.Length == 0 && uri.Fragment.Length == 0 && uri.AbsoluteUri.TrimEnd('/') == value;

    private static string? Text(JsonElement parent, string name)
    {
        if (parent.ValueKind != JsonValueKind.Object || !parent.TryGetProperty(name, out var value) || value.ValueKind != JsonValueKind.String) return null;
        try { return value.GetString(); }
        catch (InvalidOperationException) { return null; } // Not valid text, such as a lone surrogate.
    }
    private static long? Number(JsonElement parent, string name) => parent.TryGetProperty(name, out var value) &&
        value.ValueKind == JsonValueKind.Number && value.TryGetInt64(out long number) && number is > 0 and < 253402300799 ? number : null;

    public void Dispose() { http.Dispose(); callerChecks.Dispose(); checks.Dispose(); key?.Dispose(); }
}
