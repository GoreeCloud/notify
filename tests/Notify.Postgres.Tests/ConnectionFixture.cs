using System.Text.Json;
using GoreeCloud.Notify.Postgres;
using Npgsql;

internal static class ConnectionFixture
{
    public static async Task RunAsync()
    {
        const string ca = "/fixture-tls/ca.crt";
        string password = File.ReadAllText("/fixture-tls/password");
        const string db = "notify_fixture";
        const string role = "fixture_secure_publisher";
        int count = 0;
        void Check(bool ok, string name)
        {
            if (!ok) throw new Exception("FAIL " + name);
            Console.WriteLine("PASS " + name); count++;
        }
        Task<NpgsqlDataSource> Open(string host = "localhost", string user = role, string? secret = null,
            string root = ca, StorageCapability cap = StorageCapability.Publisher, int pool = 2, int port = 5432)
            => SecureConnection.OpenAsync(host, port, db, user, secret ?? password, root, cap, pool);
        async Task Reject(Func<Task<NpgsqlDataSource>> action, ConnectionFailure expected, string label)
        {
            try { await using var unexpected = await action(); }
            catch (ConnectionAdmissionException ex)
            {
                Check(ex.Failure == expected && ex.InnerException is null && !ex.Message.Contains(password), label);
                return;
            }
            throw new Exception("FAIL expected rejection " + label);
        }
        await Reject(() => Open(host: ""), ConnectionFailure.InvalidConfiguration, "missing endpoint");
        await Reject(() => Open(host: "localhost,other"), ConnectionFailure.InvalidConfiguration, "no multi-host fallback");
        await Reject(() => Open(host: "/tmp"), ConnectionFailure.InvalidConfiguration, "no unqualified socket fallback");
        await Reject(() => Open(secret: ""), ConnectionFailure.InvalidConfiguration, "missing credential");
        await Reject(() => Open(root: "/fixture-tls/nonexistent"), ConnectionFailure.InvalidConfiguration, "missing trust anchor");
        await Reject(() => Open(root: "ca.crt"), ConnectionFailure.InvalidConfiguration, "relative trust anchor refused");
        await Reject(() => Open(pool: 33), ConnectionFailure.InvalidConfiguration, "bounded pool");
        await Reject(() => Open(port: 0), ConnectionFailure.InvalidConfiguration, "explicit valid port");
        await Reject(() => Open(cap: (StorageCapability)99), ConnectionFailure.InvalidConfiguration, "invalid capability");
        await Reject(() => Open(user: "postgres"), ConnectionFailure.RejectedPrincipal, "reserved admin login refused");
        await Reject(() => Open(secret: "synthetic-wrong-password"), ConnectionFailure.RejectedPrincipal, "wrong SCRAM credential");
        await Reject(() => Open(host: "127.0.0.1"), ConnectionFailure.Unavailable, "TLS hostname mismatch");
        await Reject(() => Open(root: "/fixture-tls/wrong.crt"), ConnectionFailure.Unavailable, "untrusted TLS issuer");
        await Reject(() => Open(cap: StorageCapability.Recipient), ConnectionFailure.RejectedPrincipal, "wrong capability");
        await Reject(() => Open(user: "fixture_secure_mixed"), ConnectionFailure.RejectedPrincipal, "mixed capability roles refused");
        await Reject(() => Open(user: "fixture_secure_elevated"), ConnectionFailure.RejectedPrincipal, "elevated principal refused");
        await Reject(() => Open(user: "fixture_secure_raw"), ConnectionFailure.RejectedPrincipal, "raw schema access refused");
        await using var source = await Open();
        var store = new ScopedStore(source);
        using var payload = JsonDocument.Parse("""{"message":"TLS synthetic fixture"}""");
        Guid tenant = Guid.Parse("00000000-0000-0000-0000-000000000400");
        Guid recipient = Guid.Parse("00000000-0000-0000-0000-000000000401");
        var result = await store.PublishAsync(tenant, recipient, "tls", "alerts/security", payload.RootElement);
        Check(result.Created && result.Sequence == 1, "verified TLS SCRAM publisher writes scoped event");
        Check((await store.PublishAsync(tenant, recipient, "tls", "alerts/security", payload.RootElement)).EventId == result.EventId,
            "verified TLS pooled idempotency");
        try { await store.ReplayAsync(tenant, recipient, 0, 1); throw new Exception("FAIL replay denial"); }
        catch (StoreException ex) when (ex.Failure == StoreFailure.Denied) { Check(true, "TLS publisher cannot replay"); }
        await using var reader = await Open(user: "fixture_secure_reader", cap: StorageCapability.Recipient);
        var events = await new ScopedStore(reader).ReplayAsync(tenant, recipient, 0, 1);
        Check(events.Count == 1 && events[0].EventId == result.EventId, "verified TLS separate recipient replay");
        await using var worker = await Open(user: "fixture_secure_worker", cap: StorageCapability.Worker);
        var workerStore = new ScopedStore(worker);
        var lease = await workerStore.ClaimDeliveryAsync(tenant, 30);
        Check(lease is not null && lease.EventId == result.EventId, "verified TLS worker claim");
        Check(await workerStore.FinishAsync(tenant, recipient, result.EventId, lease!.Generation, true, 0), "verified TLS worker completion");
        Console.WriteLine($"SECURE_CONNECTION_FIXTURE_PASSED {count} checks");
    }
}
