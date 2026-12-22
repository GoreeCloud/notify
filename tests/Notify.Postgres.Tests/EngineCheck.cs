using System.Text.Json;
using GoreeCloud.Notify.Identity;

/// <summary>
/// Disposable test program for GoreeCloud Identity's engine fixture (identity/tools/access_token_fixture.py).
/// Never deploy it. Secrets and tokens arrive on stdin. Replies never contain a token.
/// </summary>
internal static class EngineCheck
{
    public static async Task RunAsync()
    {
        using var config = JsonDocument.Parse(await Console.In.ReadLineAsync() ?? throw new Exception("No configuration"));
        var root = config.RootElement;
        string Get(string name) => root.GetProperty(name).GetString()!;
        if (!System.Text.RegularExpressions.Regex.IsMatch(Get("issuer"), @"\Ahttps://127\.0\.0\.1:18765/realms/identity-access-[a-z]+-ci\z")) throw new Exception("Disposable issuer required");
        AccessTokenOptions Options(string? certificate) => new()
        {
            Issuer = Get("issuer"), Audience = Get("audience"), ApiSecret = Get("secret"), RootCertificatePath = certificate,
            Callers = root.GetProperty("callers").EnumerateObject().ToDictionary(c => c.Name, c => c.Value.GetString() switch
            {
                "person" => CallerType.Person, "service" => CallerType.Service, _ => throw new Exception("Unsupported caller type")
            }),
            KeyCache = TimeSpan.FromSeconds(root.GetProperty("keyCacheSeconds").GetInt32()), KeyCooldown = TimeSpan.FromSeconds(root.GetProperty("keyCooldownSeconds").GetInt32())
        };
        // The engine's throwaway certificate must be refused unless it was named.
        try { using var untrusted = await AccessTokenVerifier.ConnectAsync(Options(null)); throw new Exception("Untrusted certificate accepted"); }
        catch (AccessTokenException e) when (e.Failure == AccessFailure.Unavailable) { }

        using var verifier = await AccessTokenVerifier.ConnectAsync(Options(Get("caFile")));
        void Reply(object value) { Console.Out.WriteLine(JsonSerializer.Serialize(value)); Console.Out.Flush(); }
        Reply(new { ready = true });
        while (await Console.In.ReadLineAsync() is { } line)
        {
            using var request = JsonDocument.Parse(line);
            string? token = request.RootElement.GetProperty("token").GetString(), scope = request.RootElement.GetProperty("scope").GetString();
            try
            {
                // Notify itself always checks online. The offline half is tested because its results differ.
                var p = request.RootElement.GetProperty("online").GetBoolean()
                    ? await verifier.VerifyAsync(token, scope) : await verifier.VerifyOfflineAsync(token, scope, default);
                Reply(new { ok = true, principal = new { issuer = p.Issuer, subject = p.Subject, clientId = p.ClientId, callerType = p.Caller == CallerType.Person ? "person" : "service",
                    intermediary = false, scopes = p.Scopes, tokenId = p.TokenId, expiresAt = p.ExpiresUtc.ToUnixTimeSeconds() } });
            }
            catch (AccessTokenException e)
            {
                var (code, status) = e.Failure switch
                {
                    AccessFailure.InvalidToken => ("invalid_token", 401), AccessFailure.InsufficientScope => ("insufficient_scope", 403), _ => ("temporarily_unavailable", 503)
                };
                Reply(new { ok = false, code, status, reason = e.Reason });
            }
        }
    }
}
