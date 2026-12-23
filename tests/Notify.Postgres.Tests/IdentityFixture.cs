using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;
using GoreeCloud.Notify.Api;
using GoreeCloud.Notify.Identity;

/// <summary>Every refusal in Identity's access-token profile, against an in-memory issuer.</summary>
internal static class IdentityFixture
{
    public static async Task RunAsync()
    {
        int checks = 0;
        void Check(bool condition, string label)
        {
            if (!condition) throw new Exception("FAIL " + label);
            checks++;
            Console.WriteLine("PASS identity " + label);
        }
        const string Scope = "notify.inbox.read";
        async Task<AccessTokenException?> Try(AccessTokenVerifier v, string? token, string? scope = Scope)
        {
            try { await v.VerifyAsync(token, scope); return null; }
            catch (AccessTokenException e) { return e; }
        }

        var issuer = new FakeIssuer();
        using var verifier = await AccessTokenVerifier.ConnectAsync(issuer.Options());
        async Task Refused(string label, string? token, string reason, AccessFailure failure = AccessFailure.InvalidToken, string scope = Scope)
        {
            int asked = issuer.Introspections;
            var e = await Try(verifier, token, scope);
            Check(e is not null && e.Reason == reason && e.Failure == failure && issuer.Introspections == asked &&
                (string.IsNullOrEmpty(token) || !e.ToString().Contains(token)), $"{label} refused ({e?.Reason ?? "accepted"}), and Identity is not asked about it");
        }

        // Accepted callers.
        var claims = issuer.Claims(scope: Scope + " notify.devices.use");
        var person = await verifier.VerifyAsync(issuer.Token(claims), Scope);
        Check(person is { Issuer: FakeIssuer.Issuer, ClientId: FakeIssuer.Person, Caller: CallerType.Person } && person.Subject == (string)claims["sub"]! &&
            person.Scopes.SequenceEqual([Scope, "notify.devices.use"]) && person.ExpiresUtc == issuer.Clock.Now.AddSeconds(300), "person accepted with subject, permissions and end time");
        var service = await verifier.VerifyAsync(issuer.Token(issuer.Claims(FakeIssuer.Service, "notify.events.publish")), "notify.events.publish");
        Check(service.Caller == CallerType.Service && service.ClientId == FakeIssuer.Service, "service accepted");
        Check(issuer is { KeyRequests: 1, Introspections: 2 }, "keys are read once, and Identity is asked for every token");
        Check(await Try(verifier, issuer.Token(change: c => c["aud"] = new JsonArray("notify-api"))) is null, "audience list with one entry accepted");

        // Claims.
        void Late(JsonObject c, long issued, long expires) { long now = issuer.Clock.Now.ToUnixTimeSeconds(); c["iat"] = now + issued; c["exp"] = now + expires; }
        foreach (var (label, change, reason) in new (string, Action<JsonObject>, string)[]
        {
            ("another issuer", c => c["iss"] = "https://identity.example.invalid/realms/other", "issuer"),
            ("issuer with a trailing slash", c => c["iss"] = FakeIssuer.Issuer + "/", "issuer"),
            ("missing issuer", c => c.Remove("iss"), "issuer"),
            ("another audience", c => c["aud"] = "mesh-api", "audience"),
            ("missing audience", c => c.Remove("aud"), "audience"),
            ("empty audience list", c => c["aud"] = new JsonArray(), "audience"),
            ("two audiences", c => c["aud"] = new JsonArray("notify-api", "mesh-api"), "several_audiences"),
            ("same audience twice", c => c["aud"] = new JsonArray("notify-api", "notify-api"), "several_audiences"),
            ("expired token", c => Late(c, -290, -5), "expired"),
            ("missing expiry", c => c.Remove("exp"), "claims"),
            ("missing issue time", c => c.Remove("iat"), "claims"),
            ("text expiry", c => c["exp"] = "1800000300", "claims"),
            ("huge expiry", c => c["exp"] = 1e300, "format"),
            ("lifetime over 300 seconds", c => Late(c, 0, 301), "lifetime"),
            ("expiry before issue", c => Late(c, 3, 2), "lifetime"),
            ("old issue time", c => Late(c, -306, 100), "expired"),
            ("future issue time", c => Late(c, 6, 200), "not_yet_valid"),
            ("future not-before", c => c["nbf"] = issuer.Clock.Now.ToUnixTimeSeconds() + 6, "not_yet_valid"),
            ("text not-before", c => c["nbf"] = "0", "not_yet_valid"),
            ("empty subject", c => c["sub"] = "", "claims"),
            ("missing subject", c => c.Remove("sub"), "claims"),
            ("missing token ID", c => c.Remove("jti"), "claims"),
            ("missing permissions", c => c.Remove("scope"), "claims"),
            ("permissions as a list", c => c["scope"] = new JsonArray(Scope), "claims"),
            ("missing client", c => c.Remove("client_id"), "claims"),
            ("client differs from azp", c => c["azp"] = FakeIssuer.Service, "client_mismatch"),
            ("missing azp", c => c.Remove("azp"), "client_mismatch"),
            ("unlisted client", c => { c["client_id"] = "other-app"; c["azp"] = "other-app"; }, "unregistered_client"),
            ("client name in another case", c => { c["client_id"] = "Notify-App"; c["azp"] = "Notify-App"; }, "unregistered_client"),
            ("person client without a sign-in", c => c.Remove("auth_time"), "caller_type"),
            ("service client with a sign-in", c => { c["client_id"] = FakeIssuer.Service; c["azp"] = FakeIssuer.Service; }, "caller_type"),
            ("key-bound token", c => c["cnf"] = new JsonObject { ["jkt"] = "x" }, "sender_constrained"),
            ("delegated token", c => c["act"] = new JsonObject { ["sub"] = "x" }, "delegated"),
            ("token that permits delegation", c => c["may_act"] = new JsonObject { ["sub"] = "x" }, "delegated")
        }) await Refused(label, issuer.Token(change: change), reason);

        foreach (string wrong in new[] { "notify.inbox", "notify.inbox.read.all", "notify.inbox.reads", "Notify.Inbox.Read", "notify.inbox.delete", "xnotify.inbox.read" })
            await Refused("permission " + wrong, issuer.Token(issuer.Claims(scope: wrong)), "scope", AccessFailure.InsufficientScope);

        // Clock tolerance is five seconds and no more.
        Check(await Try(verifier, issuer.Token(change: c => Late(c, -290, -4))) is null, "four seconds past expiry accepted");
        Check(await Try(verifier, issuer.Token(change: c => Late(c, 5, 200))) is null, "issue time five seconds ahead accepted");

        // Header, signature and form.
        using var foreign = RSA.Create(2048);
        byte[] publicKey = Encoding.UTF8.GetBytes(issuer.Key.ExportSubjectPublicKeyInfoPem());
        byte[] Foreign(byte[] b) => foreign.SignData(b, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        string good = issuer.Token();
        var parts = good.Split('.');
        foreach (var (label, token, reason) in new (string, string?, string)[]
        {
            ("missing token", null, "size"), ("empty token", "", "size"), ("token over 8192 bytes", issuer.Token(change: c => c["x"] = new string('a', 8000)), "size"),
            ("ID token type", issuer.Token(header: h => h["typ"] = "JWT"), "type"),
            ("missing type", issuer.Token(header: h => h.Remove("typ")), "type"),
            ("type in another case", issuer.Token(header: h => h["typ"] = "AT+JWT"), "type"),
            ("no signature", issuer.Token(header: h => h["alg"] = "none", signer: _ => []), "algorithm"),
            ("HMAC with the public key", issuer.Token(header: h => h["alg"] = "HS256", signer: b => HMACSHA256.HashData(publicKey, b)), "algorithm"),
            ("RS512", issuer.Token(header: h => h["alg"] = "RS512", signer: b => issuer.Key.SignData(b, HashAlgorithmName.SHA512, RSASignaturePadding.Pkcs1)), "algorithm"),
            ("PSS signature named RS256", issuer.Token(signer: b => issuer.Key.SignData(b, HashAlgorithmName.SHA256, RSASignaturePadding.Pss)), "signature"),
            ("critical header", issuer.Token(header: h => h["crit"] = new JsonArray("exp")), "critical_header"),
            ("missing key ID", issuer.Token(header: h => h.Remove("kid")), "format"),
            ("foreign key", issuer.Token(signer: Foreign), "signature"),
            ("changed content", parts[0] + "." + issuer.Token().Split('.')[1] + "." + parts[2], "signature"),
            ("empty signature", parts[0] + "." + parts[1] + ".", "signature"),
            ("two parts", parts[0] + "." + parts[1], "format"), ("five parts", good + ".a.b", "format"), ("plain text", "not-a-token", "format"),
            ("content that is not JSON", issuer.Sign(FakeIssuer.Header().ToJsonString(), "hello"), "format"),
            ("content that is a list", issuer.Sign(FakeIssuer.Header().ToJsonString(), "[]"), "format"),
            ("repeated claim", issuer.Sign(FakeIssuer.Header().ToJsonString(), issuer.Claims().ToJsonString().Replace("{\"iss\"", "{\"sub\":\"victim\",\"iss\"")), "format"),
            ("repeated header field", issuer.Sign("{\"alg\":\"none\"," + FakeIssuer.Header().ToJsonString()[1..], issuer.Claims().ToJsonString()), "format"),
            ("space before the token", " " + good, "format")
        }) await Refused(label, token, reason);

        // A key offered inside the token is never used.
        await Refused("key supplied by the token", issuer.Token(header: h => { h["jwk"] = FakeIssuer.Jwk(foreign, "key-1"); h["jku"] = "https://attacker.example.invalid/keys"; }, signer: Foreign), "signature");

        // Online answers.
        async Task Online(string label, Func<JsonObject, JsonNode?> answer, string reason, AccessFailure failure = AccessFailure.InvalidToken)
        {
            issuer.Answer = answer;
            var e = await Try(verifier, issuer.Token());
            issuer.Answer = live => live;
            Check(e?.Reason == reason && e.Failure == failure, $"{label} refused ({e?.Reason ?? "accepted"})");
        }
        string ended = issuer.Token();
        issuer.Ended.Add(ended);
        Check((await Try(verifier, ended))?.Reason == "inactive", "revoked token refused at once");
        await Online("answer active as text", l => { l["active"] = "true"; return l; }, "inactive");
        await Online("answer without active", l => { l.Remove("active"); return l; }, "inactive");
        foreach (string name in new[] { "iss", "sub", "client_id", "jti" })
        {
            await Online("answer with another " + name, l => { l[name] = "other"; return l; }, "introspection_mismatch");
            await Online("answer without " + name, l => { l.Remove(name); return l; }, "introspection_mismatch");
        }
        await Online("permission removed since issue", l => { l["scope"] = "notify.devices.use"; return l; }, "scope", AccessFailure.InsufficientScope);
        await Online("answer without permissions", l => { l.Remove("scope"); return l; }, "scope", AccessFailure.InsufficientScope);
        await Online("answer that is a list", _ => new JsonArray(), "introspection", AccessFailure.Unavailable);
        await Online("answer null", _ => null, "introspection", AccessFailure.Unavailable);
        issuer.Answer = l => { l["scope"] = Scope + " notify.consents.manage"; return l; };
        var reduced = await verifier.VerifyAsync(issuer.Token(issuer.Claims(scope: Scope + " notify.devices.use")), Scope);
        issuer.Answer = live => live;
        Check(reduced.Scopes.SequenceEqual([Scope]), "only permissions in both the token and the answer remain");

        async Task Outage(string label, string suffix, Func<HttpResponseMessage> answer, string reason, AccessTokenVerifier v)
        {
            issuer.Override = a => a.EndsWith(suffix, StringComparison.Ordinal) ? answer() : null;
            var e = await Try(v, issuer.Token());
            issuer.Override = _ => null;
            Check(e is { Failure: AccessFailure.Unavailable } && e.Reason == reason, $"{label} refuses the call as an outage");
        }
        var broken = new (string, Func<HttpResponseMessage>)[]
        {
            ("server error", () => new(HttpStatusCode.InternalServerError)), ("redirect", () => new(HttpStatusCode.Found) { Headers = { Location = new Uri("https://attacker.example.invalid/") } }),
            ("connection failure", () => throw new HttpRequestException("unreachable")), ("timeout", () => throw new TaskCanceledException("timeout")),
            ("invalid JSON", () => new(HttpStatusCode.OK) { Content = new StringContent("<html>") }),
            ("repeated field", () => new(HttpStatusCode.OK) { Content = new StringContent("{\"active\":false,\"active\":true}") }),
            ("oversized answer", () => new(HttpStatusCode.OK) { Content = new StringContent("{\"active\":true,\"x\":\"" + new string('a', 300_000) + "\"}") })
        };
        foreach (var (label, answer) in broken)
        {
            await Outage("introspection " + label, "/introspect", answer, "introspection", verifier);
            using var cold = await AccessTokenVerifier.ConnectAsync(issuer.Options());
            await Outage("key download " + label, "/certs", answer, "keys", cold);
        }

        // Key rotation, cache limit and refresh limit.
        issuer = new FakeIssuer();
        using var rotating = await AccessTokenVerifier.ConnectAsync(issuer.Options());
        string old = issuer.Token();
        Check(await Try(rotating, old) is null && issuer.KeyRequests == 1, "first key accepted");
        using var second = RSA.Create(2048);
        string Second() => issuer.Token(header: h => h["kid"] = "key-2", signer: b => second.SignData(b, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1));
        issuer.Keys = [FakeIssuer.Jwk(issuer.Key, "key-1"), FakeIssuer.Jwk(second, "key-2")];
        Check((await Try(rotating, Second()))?.Reason == "key" && issuer.KeyRequests == 1, "unknown key within the pause causes no download");
        issuer.Clock.Now += TimeSpan.FromSeconds(30);
        Check(await Try(rotating, Second()) is null && issuer.KeyRequests == 2 && await Try(rotating, old) is null, "new key found after the pause, old one still accepted");
        for (int i = 0; i < 50; i++) await Try(rotating, issuer.Token(header: h => h["kid"] = "made-up-" + i));
        Check(issuer.KeyRequests == 2, "fifty made-up keys cause no download");
        issuer.Keys = [FakeIssuer.Jwk(second, "key-2")];
        issuer.Clock.Now += TimeSpan.FromSeconds(299);
        Check(await Try(rotating, issuer.Token()) is null && issuer.KeyRequests == 2, "cached key used within the limit");
        issuer.Clock.Now += TimeSpan.FromSeconds(1);
        Check((await Try(rotating, issuer.Token()))?.Reason == "key" && issuer.KeyRequests == 3, "withdrawn key refused once the cache ends");
        issuer.Clock.Now += TimeSpan.FromSeconds(300);
        issuer.Override = a => a.EndsWith("/certs", StringComparison.Ordinal) ? new(HttpStatusCode.BadGateway) : null;
        Check((await Try(rotating, Second()))?.Failure == AccessFailure.Unavailable, "an expired cache is not used during an outage");
        issuer.Override = _ => null;
        Check(await Try(rotating, Second()) is null, "recovers after the outage");
        int before = issuer.KeyRequests;
        issuer.Clock.Now += TimeSpan.FromSeconds(300);
        var many = await Task.WhenAll(Enumerable.Range(0, 40).Select(_ => Try(rotating, Second())));
        Check(many.All(e => e is null) && issuer.KeyRequests == before + 1, "forty calls at once share one download");

        // Limits before Identity is asked.
        issuer = new FakeIssuer();
        using (var limited = await AccessTokenVerifier.ConnectAsync(issuer.Options(checks: new(3, 1), atOnce: 2)))
        {
            for (int i = 0; i < 3; i++) if (await Try(limited, issuer.Token()) is not null) throw new Exception("FAIL budget");
            Check(await Try(limited, issuer.Token()) is { Failure: AccessFailure.RateLimited } && issuer.Introspections == 3, "a caller over budget is refused without asking Identity");
            for (int i = 0; i < 9; i++) await Try(limited, issuer.Token(signer: b => second.SignData(b, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1), change: c => c["sub"] = "victim"));
            Check(await Try(limited, issuer.Token(change: c => c["sub"] = "victim")) is null, "forged tokens do not use up someone else's budget");
            var hold = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            issuer.Hold = hold.Task;
            var asking = new[] { "a", "b" }.Select(s => Try(limited, issuer.Token(change: c => c["sub"] = s))).ToArray();
            for (int i = 0; i < 200 && issuer.Introspections < 6; i++) await Task.Delay(10);
            Check(await Try(limited, issuer.Token(change: c => c["sub"] = "c")) is { Failure: AccessFailure.Unavailable, Reason: "busy" }, "questions to Identity at the same time are limited");
            hold.SetResult();
            Check((await Task.WhenAll(asking)).All(e => e is null) && await Try(limited, issuer.Token(change: c => c["sub"] = "c")) is null, "waiting questions complete and free their places");
        }

        // Notify's own key instead of a shared secret.
        string folder = Directory.CreateTempSubdirectory("notify-key-").FullName;
        try
        {
            string Write(string name, string text, UnixFileMode mode = UnixFileMode.UserRead | UnixFileMode.UserWrite)
            {
                string path = Path.Combine(folder, name);
                File.WriteAllText(path, text);
                if (!OperatingSystem.IsWindows()) File.SetUnixFileMode(path, mode);
                return path;
            }
            using var own = ECDsa.Create(ECCurve.NamedCurves.nistP256);
            string pem = own.ExportPkcs8PrivateKeyPem() + "\n", keyFile = Write("good.key", pem);
            issuer = new FakeIssuer { ClientKey = own };
            using (var keyed = await AccessTokenVerifier.ConnectAsync(issuer.Options(keyPath: keyFile)))
            {
                var answers = await Task.WhenAll(Enumerable.Range(0, 40).Select(_ => Try(keyed, issuer.Token())));
                Check(answers.All(e => e is null) && issuer.Proofs.Select(p => (string)p["jti"]!).Distinct().Count() == 40, "forty calls at once each carry a new proof made with Notify's key");
                using var stranger = ECDsa.Create(ECCurve.NamedCurves.nistP256);
                issuer.ClientKey = stranger;
                Check(await Try(keyed, issuer.Token()) is { Failure: AccessFailure.Unavailable }, "a key that Identity does not know refuses every call");
            }
            issuer.ClientKey = own;
            using (var shared = await AccessTokenVerifier.ConnectAsync(issuer.Options()))
                Check(await Try(shared, issuer.Token()) is { Failure: AccessFailure.Unavailable }, "the shared secret no longer works for a service with a key");
            File.CreateSymbolicLink(Path.Combine(folder, "link.key"), keyFile);
            using var large = ECDsa.Create(ECCurve.NamedCurves.nistP384);
            foreach (var (label, path) in new[]
            {
                ("missing", Path.Combine(folder, "none.key")), ("relative", "good.key"), ("linked", Path.Combine(folder, "link.key")),
                ("readable by others", Write("open.key", pem, UnixFileMode.UserRead | UnixFileMode.UserWrite | UnixFileMode.GroupRead)), ("empty", Write("empty.key", "")),
                ("other text", Write("text.key", "a password")), ("a public key", Write("public.key", own.ExportSubjectPublicKeyInfoPem())), ("a P-384 key", Write("large.key", large.ExportPkcs8PrivateKeyPem())),
                ("an RSA key", Write("rsa.key", issuer.Key.ExportPkcs8PrivateKeyPem())), ("two keys", Write("two.key", pem + pem)), ("a cut key", Write("cut.key", pem.Replace(pem[60..70], "")))
            })
            {
                ArgumentException? refused = null;
                try { using var v = await AccessTokenVerifier.ConnectAsync(issuer.Options(keyPath: path)); } catch (ArgumentException e) { refused = e; }
                Check(refused is not null && !refused.ToString().Contains(pem[40..60]), $"key file that is {label} is not accepted");
            }
        }
        finally { Directory.Delete(folder, true); issuer = new FakeIssuer(); }

        // Unusable key sets.
        using var small = RSA.Create(1024);
        foreach (var (label, keys, reason) in new (string, JsonArray, string)[]
        {
            ("two keys with one ID", [FakeIssuer.Jwk(issuer.Key, "key-1"), FakeIssuer.Jwk(foreign, "key-1")], "keys"),
            ("short key", [FakeIssuer.Jwk(small, "key-1")], "keys"),
            ("encryption key", [FakeIssuer.Jwk(issuer.Key, "key-1", use: "enc")], "key"),
            ("key for another algorithm", [FakeIssuer.Jwk(issuer.Key, "key-1", alg: "RS512")], "key")
        })
        {
            issuer.Keys = keys;
            using var fresh = await AccessTokenVerifier.ConnectAsync(issuer.Options());
            Check((await Try(fresh, issuer.Token()))?.Reason == reason, label + " is not used");
        }

        // Configuration.
        async Task<bool> Rejected<T>(AccessTokenOptions options) where T : Exception
        {
            try { using var v = await AccessTokenVerifier.ConnectAsync(options); return false; }
            catch (T e) { return !e.ToString().Contains(issuer.Secret); }
        }
        AccessTokenOptions With(string? iss = null, string? secret = null, Dictionary<string, CallerType>? callers = null, string? root = null, HttpMessageHandler? handler = null)
            => new() { Issuer = iss ?? FakeIssuer.Issuer, ApiSecret = secret ?? issuer.Secret, Handler = root is null ? handler ?? issuer : null, RootCertificatePath = root,
                Callers = callers ?? new() { [FakeIssuer.Person] = CallerType.Person } };
        foreach (string bad in new[] { "", "identity", "http://identity.example.invalid/realms/space", FakeIssuer.Issuer + "/", FakeIssuer.Issuer + "?a=b", FakeIssuer.Issuer + "#a",
            "https://user@identity.example.invalid/realms/space", "https://identity.example.invalid/realms/../space" })
            Check(await Rejected<ArgumentException>(With(iss: bad)), $"issuer '{bad}' is not accepted as configuration");
        Check(await Rejected<ArgumentException>(With(secret: "")), "empty secret is not accepted");
        Check(await Rejected<ArgumentException>(new() { Issuer = FakeIssuer.Issuer, Callers = With().Callers, Handler = issuer }) &&
            await Rejected<ArgumentException>(new() { Issuer = FakeIssuer.Issuer, Callers = With().Callers, Handler = issuer, ApiSecret = issuer.Secret, ApiKeyPath = "/x" }), "neither or both of key and secret are not accepted");
        Check(await Rejected<ArgumentException>(With(callers: [])), "empty caller list is not accepted");
        Check(await Rejected<ArgumentException>(With(callers: new() { ["a"] = (CallerType)9 })), "unknown caller type is not accepted");
        Check(await Rejected<ArgumentException>(With(root: "/nonexistent/ca.pem")), "missing root certificate is not accepted");
        Check(await Rejected<ArgumentException>(issuer.Options(cache: TimeSpan.FromSeconds(301))), "key cache over 300 seconds is not accepted");
        Check(await Rejected<ArgumentException>(issuer.Options(cooldown: TimeSpan.FromSeconds(31))), "refresh pause over 30 seconds is not accepted");
        Check(await Rejected<ArgumentException>(issuer.Options(checks: new(0, 1))) && await Rejected<ArgumentException>(issuer.Options(atOnce: 0)), "zero limits are not accepted");
        foreach (var (name, value) in new[] { ("issuer", "https://identity.example.invalid/realms/other"), ("jwks_uri", "https://attacker.example.invalid/keys"),
            ("jwks_uri", "http://identity.example.invalid/realms/space/certs"), ("jwks_uri", FakeIssuer.Issuer + "/../other/certs"), ("introspection_endpoint", FakeIssuer.Issuer + ".example.invalid/x") })
        {
            var original = (string)issuer.Metadata[name]!;
            issuer.Metadata[name] = value;
            Check(await Rejected<AccessTokenException>(issuer.Options()), $"metadata with {name} {value} is not accepted");
            issuer.Metadata[name] = original;
        }
        Console.WriteLine($"IDENTITY_FIXTURE_PASSED {checks}");
    }
}
