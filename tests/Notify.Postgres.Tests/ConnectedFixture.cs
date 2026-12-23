using System.Diagnostics;
using System.Text.Json;
using GoreeCloud.Notify.Delivery;
using GoreeCloud.Notify.Postgres;

// Real database over verified TLS, synthetic devices in this process. No network sender.
internal static class ConnectedFixture
{
    private static readonly Guid Tenant = Guid.Parse("00000000-0000-0000-0000-000000000700");
    private static readonly Guid Home = Guid.Parse("00000000-0000-0000-0000-000000000701");
    private static readonly Guid Away = Guid.Parse("00000000-0000-0000-0000-000000000702");
    private static readonly Guid Source = Guid.Parse("00000000-0000-0000-0000-000000000703");
    private const string Topic = "alerts/device";
    private static readonly DeliveryWorkerOptions Fast = new()
    { LeaseSeconds = 15, ConfirmTimeout = TimeSpan.FromMilliseconds(400), PollInterval = TimeSpan.FromMilliseconds(100) };

    public static async Task RunAsync()
    {
        const string ca = "/fixture-tls/ca.crt";
        string password = File.ReadAllText("/fixture-tls/password");
        Task<AdmittedStorage> Open(string login, StorageCapability capability) => SecureConnection.OpenAdmittedAsync(
            "localhost", 5432, "notify_fixture", login, password, ca, capability, 4);
        await using var pub = await Open("fixture_secure_publisher", StorageCapability.Publisher);
        await using var owner = await Open("fixture_secure_manager", StorageCapability.Recipient);
        await using var work = await Open("fixture_secure_worker", StorageCapability.Worker);
        int checks = 0;
        void Check(bool condition, string label)
        {
            if (!condition) throw new Exception("FAIL " + label);
            checks++;
            Console.WriteLine("PASS connected delivery " + label);
        }
        void Rejects(Action action, string label)
        {
            try { action(); } catch (ArgumentException) { Check(true, label); return; }
            throw new Exception("FAIL expected rejection " + label);
        }
        async Task<Guid> Publish(Guid recipient, string key)
        {
            using var json = JsonDocument.Parse("""{"message":"synthetic device alert"}""");
            return (await pub.Store.PublishAsync(Tenant, recipient, key, Topic, json.RootElement)).EventId;
        }
        Task Consent(Guid recipient, bool on) => owner.Store.SetConsentAsync(Tenant, recipient, Source, Topic, on);
        static async Task<OutgoingDelivery?> Next(DeviceConnection device, int milliseconds = 5000)
        {
            using var limit = new CancellationTokenSource(milliseconds);
            try { await foreach (var item in device.ReadAllAsync(limit.Token)) return item; }
            catch (OperationCanceledException) { }
            return null;
        }

        Rejects(() => _ = new AdmittedDeliveryStore(pub), "publisher storage refused");
        Rejects(() => _ = new AdmittedDeliveryStore(owner), "recipient storage refused");
        var store = new AdmittedDeliveryStore(work);
        Rejects(() => _ = new DeliveryWorker(store, new DeviceHub(), Tenant, Fast with { ConfirmTimeout = TimeSpan.FromSeconds(6) }),
            "confirmation time must fit the lease");
        Rejects(() => _ = new DeliveryWorker(store, new DeviceHub(), Guid.Empty), "empty tenant refused");

        await Consent(Home, true);
        await Consent(Away, true);

        // Quiet hours around this moment. First, while nothing else is waiting.
        {
            var night = new DeviceHub();
            using var phone = night.Connect(Tenant, Home, Guid.NewGuid())!;
            var sleeper = new DeliveryWorker(store, night, Tenant, Fast);
            Task<bool> Quiet() => owner.Store.SetQuietHoursAsync(Tenant, Home, Around(-60, 60));
            async Task<long> Arrives(Guid id)
            {
                var pass = sleeper.RunOnceAsync(default);
                var item = await Next(phone);
                if (item is null || item.EventId != id) return 0;
                phone.Confirm(id, item.Generation);
                return await pass == DeliveryStep.Delivered ? item.Generation : 0;
            }
            Check(await Quiet(), "quiet hours begin at once");
            var asleep = await Publish(Home, "quiet-1");
            for (int i = 0; i < 12; i++) if (await sleeper.RunOnceAsync(default) != DeliveryStep.Idle) throw new Exception("FAIL quiet pass");
            await owner.Store.SetConsentAsync(Tenant, Home, Source, Topic, true, duringQuietHours: true);
            Check(await Arrives(asleep) == 1, "an alert that waited lost no attempt and arrives once its source may deliver during quiet hours");
            await owner.Store.SetConsentAsync(Tenant, Home, Source, Topic, true, duringQuietHours: false);
            await owner.Store.ClearQuietHoursAsync(Tenant, Home);
            var late = await Publish(Home, "quiet-2");
            var falling = new HookedStore(store) { AfterClaim = Quiet };
            Check(await new DeliveryWorker(falling, night, Tenant, Fast).RunOnceAsync(default) == DeliveryStep.Withheld && await Next(phone, 200) is null
                && await sleeper.RunOnceAsync(default) == DeliveryStep.Idle, "quiet hours that begin before sending withhold content");
            Check(!await owner.Store.SetQuietHoursAsync(Tenant, Home, Around(60, 120)) && await Arrives(late) == 2, "the alert arrives outside quiet hours");
            Check(await owner.Store.ClearQuietHoursAsync(Tenant, Home) && !await owner.Store.ClearQuietHoursAsync(Tenant, Home)
                && await owner.Store.GetQuietHoursAsync(Tenant, Home) is null, "turning quiet hours off forgets them");

            static QuietHours Around(int from, int to)
            {
                var now = DateTime.UtcNow;
                TimeOnly Minute(int offset) { var t = now.AddMinutes(offset); return new(t.Hour, t.Minute); }
                return new(Minute(from), Minute(to), "UTC");
            }
        }
        var hub = new DeviceHub();
        var worker = new DeliveryWorker(store, hub, Tenant, Fast);

        // Nobody connected: far more passes than the five attempts an event has.
        var waiting = await Publish(Away, "away-1");
        for (int i = 0; i < 12; i++) if (await worker.RunOnceAsync(default) != DeliveryStep.Idle) throw new Exception("FAIL offline pass");
        using (var home = hub.Connect(Tenant, Home, Guid.NewGuid())!)
            for (int i = 0; i < 12; i++) if (await worker.RunOnceAsync(default) != DeliveryStep.Idle) throw new Exception("FAIL other recipient pass");
        using (var phone = hub.Connect(Tenant, Away, Guid.NewGuid())!)
        {
            var pass = worker.RunOnceAsync(default);
            var item = await Next(phone);
            Check(item?.EventId == waiting && item.Generation == 1, "offline event used no attempt and arrives on connecting");
            Check(item!.Payload.GetProperty("message").GetString() == "synthetic device alert" && item.Topic == Topic &&
                item.Sequence == 1 && item.Publisher == Source && item.PublisherName == "Connected Fixture", "content, sequence and named publisher intact");
            Check(item.ToString() == "OutgoingDelivery { content redacted }", "content excluded from ToString");
            Check(!phone.Confirm(waiting, 2) && !phone.Confirm(Guid.NewGuid(), 1), "wrong event or generation not confirmed");
            using (var stranger = hub.Connect(Tenant, Home, Guid.NewGuid())!)
                Check(!stranger.Confirm(waiting, 1), "another recipient cannot confirm");
            Check(phone.Confirm(waiting, item.Generation) && await pass == DeliveryStep.Delivered, "confirmed event delivered");
            Check(!phone.Confirm(waiting, item.Generation), "late confirmation reported");
            Check(await worker.RunOnceAsync(default) == DeliveryStep.Idle, "delivered once");
        }
        Check(hub.ReadyRecipients(Tenant, 10).Count == 0, "disconnected devices are not ready");

        // Two devices: one confirmation is enough, and the silent one stays connected.
        using (var phone = hub.Connect(Tenant, Home, Guid.NewGuid())!)
        using (var tablet = hub.Connect(Tenant, Home, Guid.NewGuid())!)
        {
            var id = await Publish(Home, "home-1");
            var pass = worker.RunOnceAsync(default);
            var a = await Next(phone);
            var b = await Next(tablet);
            Check(a?.EventId == id && b?.EventId == id && phone.Confirm(id, a.Generation) && await pass == DeliveryStep.Delivered,
                "every device receives it and one confirms");
        }

        // A dead connection costs one attempt, then the event waits for a working device.
        var silent = hub.Connect(Tenant, Home, Guid.NewGuid())!;
        var lost = await Publish(Home, "home-2");
        Check(await worker.RunOnceAsync(default) == DeliveryStep.Unconfirmed, "unconfirmed handover is not called delivered");
        Check(hub.ReadyRecipients(Tenant, 10).Count == 0 && await Next(silent, 300) is null,
            "silent device dropped and its queued content discarded");
        silent.Dispose();
        using (var phone = hub.Connect(Tenant, Home, Guid.NewGuid())!)
        {
            Check(await worker.RunOnceAsync(default) == DeliveryStep.Idle, "retry waits");
            var clock = Stopwatch.StartNew();
            using var stop = new CancellationTokenSource();
            var running = worker.RunAsync(stop.Token);
            var again = await Next(phone, 9000);
            Check(again?.EventId == lost && again.Generation == 2 && clock.Elapsed > TimeSpan.FromSeconds(3), "retried later with the same event ID");
            phone.Confirm(lost, again!.Generation);
            var live = await Publish(Home, "home-3");
            var next = await Next(phone);
            Check(next?.EventId == live, "running worker finds new events");
            phone.Confirm(live, next!.Generation);
            await stop.CancelAsync();
            await running;
            Check(true, "worker stops cleanly");
        }

        // Stopping during a handover: the outcome is unknown, so the attempt counts.
        using (var phone = hub.Connect(Tenant, Home, Guid.NewGuid())!)
        {
            await Publish(Home, "home-4");
            using var stop = new CancellationTokenSource();
            var slow = new DeliveryWorker(store, hub, Tenant, Fast with { ConfirmTimeout = TimeSpan.FromSeconds(5) });
            var pass = slow.RunOnceAsync(stop.Token);
            Check(await Next(phone) is not null, "handover started");
            await stop.CancelAsync();
            Check(await pass == DeliveryStep.Unconfirmed, "interrupted handover counts as unconfirmed");
        }

        // Consent withdrawn between claim and content: nothing reaches the channel.
        using (var phone = hub.Connect(Tenant, Away, Guid.NewGuid())!)
        {
            await Publish(Away, "away-2");
            var revoking = new HookedStore(store) { AfterClaim = () => Consent(Away, false) };
            Check(await new DeliveryWorker(revoking, hub, Tenant, Fast).RunOnceAsync(default) == DeliveryStep.Withheld
                && await Next(phone, 200) is null, "consent withdrawn before sending withholds content");
            Check(await worker.RunOnceAsync(default) == DeliveryStep.Idle, "withheld event is not claimed again");
            await Consent(Away, true);

            // The device leaves between claim and handover, more often than there are attempts.
            var brief = await Publish(Away, "away-3");
            for (int i = 0; i < 7; i++)
            {
                var visitor = new DeviceHub();
                var link = visitor.Connect(Tenant, Away, Guid.NewGuid())!;
                var leaving = new HookedStore(store) { AfterClaim = () => { link.Dispose(); return Task.CompletedTask; } };
                if (await new DeliveryWorker(leaving, visitor, Tenant, Fast).RunOnceAsync(default) != DeliveryStep.NotSent)
                    throw new Exception("FAIL departure pass");
            }
            var pass = worker.RunOnceAsync(default);
            var item = await Next(phone);
            Check(item?.EventId == brief && item.Generation == 8, "departures before handover cost no attempt");
            phone.Confirm(brief, item!.Generation);
            Check(await pass == DeliveryStep.Delivered, "event still delivered");

            // Storage faults around the handover.
            var unstored = await Publish(Away, "away-4");
            var failing = new HookedStore(store) { FinishFails = true };
            pass = new DeliveryWorker(failing, hub, Tenant, Fast).RunOnceAsync(default);
            item = await Next(phone);
            phone.Confirm(unstored, item!.Generation);
            Check(await pass == DeliveryStep.DeliveredUnrecorded, "confirmation that could not be stored is reported");
            failing = new HookedStore(store) { ClaimFailure = StoreFailure.Unavailable };
            Check(await new DeliveryWorker(failing, hub, Tenant, Fast).RunOnceAsync(default) == DeliveryStep.StorageUnavailable, "storage outage reported");
        }

        // A worker without a grant stops instead of retrying for ever.
        var foreign = new DeviceHub();
        var elsewhere = Guid.NewGuid();
        using (foreign.Connect(elsewhere, Home, Guid.NewGuid()))
        {
            try
            {
                await new DeliveryWorker(store, foreign, elsewhere, Fast).RunAsync(default).WaitAsync(TimeSpan.FromSeconds(10));
                throw new Exception("FAIL ungranted worker kept running");
            }
            catch (StoreException e) { Check(e.Failure == StoreFailure.Denied, "worker without a grant stops"); }
        }

        await HubChecks(Check);
        Console.WriteLine($"CONNECTED_DELIVERY_ADAPTER_PASSED {checks} checks");
    }

    private static async Task HubChecks(Action<bool, string> check)
    {
        var hub = new DeviceHub(maxDevices: 9);
        var device = Guid.NewGuid();
        var signal = hub.NextChange();
        var first = hub.Connect(Tenant, Home, device)!;
        check(signal.IsCompleted && !hub.NextChange().IsCompleted, "connecting wakes the worker once");
        var second = hub.Connect(Tenant, Home, device)!;
        check(await Ended(first), "reconnecting ends the earlier connection");
        first.Dispose();
        check(hub.ReadyRecipients(Tenant, 10).Count == 1, "disposing the earlier connection keeps the new one");
        for (int i = 1; i < DeviceHub.MaxDevicesPerRecipient; i++) hub.Connect(Tenant, Home, Guid.NewGuid());
        check(hub.Connect(Tenant, Home, Guid.NewGuid()) is null, "device limit per recipient");
        check(hub.Connect(Tenant, Away, Guid.NewGuid()) is not null && hub.Connect(Tenant, Guid.NewGuid(), Guid.NewGuid()) is null, "device limit in total");
        check(hub.ReadyRecipients(Guid.NewGuid(), 10).Count == 0, "tenants are separate");
        var seen = Enumerable.Range(0, 2).SelectMany(_ => hub.ReadyRecipients(Tenant, 1)).ToHashSet();
        check(seen.Count == 2, "recipients take turns when there are too many");

        // A device that stops reading is dropped once its queue is full, while another confirms.
        hub = new DeviceHub();
        var stuck = hub.Connect(Tenant, Home, Guid.NewGuid())!;
        using var reader = hub.Connect(Tenant, Home, Guid.NewGuid())!;
        using var stop = new CancellationTokenSource();
        var reading = Task.Run(async () => { await foreach (var d in reader.ReadAllAsync(stop.Token)) reader.Confirm(d.EventId, d.Generation); });
        using var json = JsonDocument.Parse("{}");
        for (int i = 0; i < 20; i++)
            if (await hub.SendAsync(new OutgoingDelivery(Tenant, Home, Guid.NewGuid(), 1, Topic, json.RootElement.Clone(), DateTime.UtcNow, i + 1, Source, null),
                TimeSpan.FromSeconds(5), default) != DeliveryOutcome.Confirmed) throw new Exception("FAIL mixed devices");
        check(await Ended(stuck), "a device that stops reading is dropped without blocking the others");
        await stop.CancelAsync();
        try { await reading; } catch (OperationCanceledException) { }

        static async Task<bool> Ended(DeviceConnection connection)
        {
            using var limit = new CancellationTokenSource(1000);
            try { await foreach (var _ in connection.ReadAllAsync(limit.Token)) return false; return true; }
            catch (OperationCanceledException) { return false; }
        }
    }

    private sealed class HookedStore(IDeliveryStore inner) : IDeliveryStore
    {
        public Func<Task>? AfterClaim { get; init; }
        public bool FinishFails { get; init; }
        public StoreFailure? ClaimFailure { get; init; }
        public async Task<DeliveryLease?> ClaimAsync(Guid tenant, int seconds, IReadOnlyCollection<Guid> recipients, CancellationToken ct)
        {
            if (ClaimFailure is { } failure) throw new StoreException(failure);
            var lease = await inner.ClaimAsync(tenant, seconds, recipients, ct);
            if (lease is not null && AfterClaim is not null) await AfterClaim();
            return lease;
        }
        public Task<PreparedDelivery?> PrepareAsync(Guid tenant, DeliveryLease lease, CancellationToken ct) => inner.PrepareAsync(tenant, lease, ct);
        public Task<bool> FinishAsync(Guid tenant, DeliveryLease lease, bool confirmed, int delaySeconds, CancellationToken ct)
            => FinishFails ? throw new StoreException(StoreFailure.Unavailable) : inner.FinishAsync(tenant, lease, confirmed, delaySeconds, ct);
        public Task<bool> ReleaseAsync(Guid tenant, DeliveryLease lease, CancellationToken ct) => inner.ReleaseAsync(tenant, lease, ct);
        public Task<int> ReapAsync(Guid tenant, int limit, CancellationToken ct) => inner.ReapAsync(tenant, limit, ct);
    }
}
