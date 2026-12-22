using System.Security.Claims;
using GoreeCloud.Notify.Api;
using GoreeCloud.Notify.Postgres;

internal static class ResolverFixture
{
    public static async Task RunAsync(IssuerStreamAuthorizer resolver, List<StreamGrant> entries,
        AdmittedStorage pub, AdmittedStorage read)
    {
        int checks = 0;
        void Check(bool ok, string label)
        {
            if (!ok) throw new Exception("FAIL " + label);
            Console.WriteLine("PASS resolver " + label);
            checks++;
        }
        ClaimsPrincipal Principal(string issuer = HttpFixture.Issuer, string subject = "publisher",
            string? scheme = HttpFixture.Scheme, params Claim[] extras) =>
            new(new ClaimsIdentity(new[] { new Claim("iss", issuer), new Claim("sub", subject) }.Concat(extras), scheme));
        async Task Deny(ClaimsPrincipal principal, string label, StreamOperation operation = StreamOperation.Publish)
            => Check(await resolver.AuthorizeAsync(principal, operation, default) is null, label);
        void Invalid(string issuer, string scheme, IEnumerable<StreamGrant> grants, string label)
        {
            try { _ = new IssuerStreamAuthorizer(issuer, scheme, grants); }
            catch (ArgumentException e) { Check(e.InnerException is null && e.Message.StartsWith("Invalid Notify"), label); return; }
            throw new Exception("FAIL " + label);
        }
        var binding = await resolver.AuthorizeAsync(Principal(), StreamOperation.Publish, default);
        Check(binding is not null && binding.Tenant == HttpFixture.Tenant &&
            binding.Recipient == HttpFixture.Recipient && ReferenceEquals(binding.Store, pub.Store), "exact issuer/subject binding");
        var readBinding = await resolver.AuthorizeAsync(Principal(subject: "recipient"), StreamOperation.Replay, default);
        Check(readBinding is not null && ReferenceEquals(readBinding.Store, read.Store), "separate read capability");
        await Deny(Principal(issuer: "https://foreign.example.invalid"), "foreign issuer");
        await Deny(Principal(issuer: HttpFixture.Issuer + "/"), "no issuer normalization");
        await Deny(Principal(subject: "Publisher"), "case-sensitive subject");
        await Deny(Principal(subject: "publisher "), "no subject trimming");
        await Deny(Principal(scheme: null), "unauthenticated");
        await Deny(Principal(scheme: "Other"), "unexpected authentication type");
        await Deny(Principal(extras: [new Claim("sub", "publisher")]), "duplicate subject");
        await Deny(Principal(extras: [new Claim("iss", HttpFixture.Issuer)]), "duplicate issuer");
        await Deny(new ClaimsPrincipal(new ClaimsIdentity([new Claim("iss",HttpFixture.Issuer),
            new Claim(ClaimTypes.NameIdentifier,"publisher")],HttpFixture.Scheme)), "mapped subject fallback forbidden");
        await Deny(new ClaimsPrincipal(new ClaimsIdentity([new Claim("sub","publisher")],HttpFixture.Scheme)), "missing issuer");
        var combined = Principal();
        combined.AddIdentity(new ClaimsIdentity([new Claim("sub","publisher")]));
        await Deny(combined, "multiple identities rejected");
        await Deny(Principal(), "publisher cannot replay", StreamOperation.Replay);
        await Deny(Principal(), "publisher cannot manage consent", StreamOperation.ManageConsent);
        await Deny(Principal(), "publisher cannot use devices", StreamOperation.UseDevices);
        await Deny(Principal(), "publisher cannot delete", StreamOperation.DeleteEvents);
        await Deny(Principal(), "invalid operation", (StreamOperation)99);
        await Deny(Principal(subject: new string('a',257)), "oversize subject");
        using var cancelled = new CancellationTokenSource();
        cancelled.Cancel();
        try { await resolver.AuthorizeAsync(Principal(), StreamOperation.Publish, cancelled.Token); throw new Exception("FAIL cancel"); }
        catch (OperationCanceledException) { Check(true, "cancellation"); }
        Invalid("http://identity.example.invalid",HttpFixture.Scheme,entries,"HTTPS issuer required");
        Invalid(HttpFixture.Issuer+"?query=1",HttpFixture.Scheme,entries,"query issuer rejected");
        Invalid("https://user@identity.example.invalid",HttpFixture.Scheme,entries,"credential issuer rejected");
        Invalid(HttpFixture.Issuer,"",entries,"explicit scheme required");
        Invalid(HttpFixture.Issuer,HttpFixture.Scheme,[],"empty grants rejected");
        Invalid(HttpFixture.Issuer,HttpFixture.Scheme,[entries[0],entries[0]],"duplicate grant rejected");
        Invalid(HttpFixture.Issuer,HttpFixture.Scheme,[entries[0],entries[0] with { Subject="different" }],"shared login rejected");
        Invalid(HttpFixture.Issuer,HttpFixture.Scheme,[entries[0] with { Storage=read }],"capability mismatch rejected");
        Invalid(HttpFixture.Issuer,HttpFixture.Scheme,[entries[0] with { Tenant=Guid.Empty }],"empty scope rejected");
        Invalid(HttpFixture.Issuer,HttpFixture.Scheme,[entries[0] with { Subject=" " }],"invalid grant subject");
        Console.WriteLine($"RESOLVER_FIXTURE_PASSED {checks} checks");
    }
}
