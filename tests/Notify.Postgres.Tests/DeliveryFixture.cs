using System.Text.Json;
using GoreeCloud.Notify.Postgres;

internal static class DeliveryFixture
{
    public static async Task RunAsync()
    {
        const string ca = "/fixture-tls/ca.crt";
        string password = File.ReadAllText("/fixture-tls/password");
        var tenant = Guid.Parse("00000000-0000-0000-0000-000000000600");
        var recipient = Guid.Parse("00000000-0000-0000-0000-000000000601");
        await using var pub = await SecureConnection.OpenAsync("localhost", 5432, "notify_fixture",
            "fixture_secure_publisher", password, ca, StorageCapability.Publisher, 2);
        await using var worker = await SecureConnection.OpenAsync("localhost", 5432, "notify_fixture",
            "fixture_secure_worker", password, ca, StorageCapability.Worker, 2);
        var publisher = new ScopedStore(pub);
        var dispatcher = new ScopedStore(worker);
        int checks = 0;
        void Check(bool condition, string label)
        {
            if (!condition) throw new Exception("FAIL " + label);
            checks++;
            Console.WriteLine("PASS delivery adapter " + label);
        }
        async Task Reject(Func<Task> action, StoreFailure expected, string label)
        {
            try { await action(); }
            catch (StoreException e) { Check(e.Failure == expected && e.InnerException is null, label); return; }
            throw new Exception("FAIL expected rejection " + label);
        }
        using var json = JsonDocument.Parse("""{"message":"synthetic delivery payload"}""");
        var held = await publisher.PublishAsync(tenant, recipient, "held", "alerts/held", json.RootElement);
        Check(held.Created, "unconsented event published to durable history");
        Check(await dispatcher.ClaimDeliveryAsync(tenant, 30) is null, "unconsented event not leased");
        Check(await dispatcher.PrepareDeliveryAsync(tenant, recipient, held.EventId, 1) is null, "unconsented payload denied");
        var allowed = await publisher.PublishAsync(tenant, recipient, "allowed", "alerts/delivery", json.RootElement);
        var lease = await dispatcher.ClaimDeliveryAsync(tenant, 30);
        Check(lease is not null && lease.EventId == allowed.EventId && lease.Attempts == 1 && lease.Generation == 1,
            "only consent-eligible event leased");
        Check(await dispatcher.PrepareDeliveryAsync(tenant, recipient, allowed.EventId, 2) is null, "wrong generation denied");
        var ready = await dispatcher.PrepareDeliveryAsync(tenant, recipient, allowed.EventId, lease!.Generation);
        Check(ready is not null && ready.Topic == "alerts/delivery" && ready.CreatedUtc.Kind == DateTimeKind.Utc &&
            ready.Payload.GetProperty("message").GetString() == "synthetic delivery payload", "scoped payload cloned and readable");
        Check(ready!.ToString() == "PreparedDelivery { content redacted }", "prepared content excluded from ToString");
        await Reject(() => publisher.PrepareDeliveryAsync(tenant, recipient, allowed.EventId, 1), StoreFailure.Denied, "publisher cannot prepare");
        await Reject(() => publisher.ClaimDeliveryAsync(tenant, 30), StoreFailure.Denied, "publisher cannot claim");
        await Reject(() => dispatcher.ClaimDeliveryAsync(Guid.Empty, 30), StoreFailure.Invalid, "empty tenant rejected");
        await Reject(() => dispatcher.ClaimDeliveryAsync(tenant, 4), StoreFailure.Invalid, "lease bound");
        await Reject(() => dispatcher.PrepareDeliveryAsync(tenant, recipient, allowed.EventId, 0), StoreFailure.Invalid, "invalid generation");
        using var cts = new CancellationTokenSource();
        cts.Cancel();
        try { await dispatcher.PrepareDeliveryAsync(tenant, recipient, allowed.EventId, 1, cts.Token); throw new Exception("FAIL cancellation"); }
        catch (OperationCanceledException) { Check(true, "pre-cancelled preparation"); }
        // Synthetic completion only: no provider has been called.
        Check(await dispatcher.FinishAsync(tenant, recipient, allowed.EventId, 1, true, 0), "synthetic lease completion");
        Check(await dispatcher.PrepareDeliveryAsync(tenant, recipient, allowed.EventId, 1) is null, "terminal payload denied");
        Check(await dispatcher.ClaimDeliveryAsync(tenant, 30) is null, "held event remains pending");
        Console.WriteLine($"DELIVERY_ADAPTER_FIXTURE_PASSED {checks} checks");
    }
}
