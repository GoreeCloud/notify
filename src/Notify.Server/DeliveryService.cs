using GoreeCloud.Notify.Delivery;
using GoreeCloud.Notify.Postgres;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;

namespace GoreeCloud.Notify.Server;

/// <summary>Keeps the delivery worker running. If storage refuses it, everything else goes on, Notify reports
/// that it is not ready, and the worker is tried again.</summary>
internal sealed class DeliveryService(DeviceHub hub, Guid tenant, AdmittedStorage first, ILogger<DeliveryService> log) : BackgroundService
{
    private sealed record Run(AdmittedStorage Storage) { internal readonly CancellationTokenSource Replaced = new(); }
    private static readonly TimeSpan Settle = TimeSpan.FromSeconds(2), Retry = TimeSpan.FromSeconds(15);
    private Run current = new(first);
    private volatile bool working;
    private long lastWarning;

    /// <summary>True while the worker runs and its database connection answers.</summary>
    internal async Task<bool> WorkingAsync(CancellationToken ct)
    {
        if (!working) return false;
        try { return await Volatile.Read(ref current).Storage.PingAsync(ct).ConfigureAwait(false); }
        catch (ObjectDisposedException) { return false; } // Replaced just now.
    }

    /// <summary>Carry on with another storage handle. The old one is closed after the running pass.</summary>
    internal void Replace(AdmittedStorage next) => Interlocked.Exchange(ref current, new Run(next)).Replaced.Cancel();

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        while (true)
        {
            var run = Volatile.Read(ref current);
            using (var stop = CancellationTokenSource.CreateLinkedTokenSource(stoppingToken, run.Replaced.Token))
            {
                try
                {
                    var delivering = new DeliveryWorker(new AdmittedDeliveryStore(run.Storage), hub, tenant, observer: Observe).RunAsync(stop.Token);
                    // A refused worker stops at once, so only one that is still running counts.
                    working = await Task.WhenAny(delivering, Task.Delay(Settle, CancellationToken.None)).ConfigureAwait(false) != delivering;
                    await delivering.ConfigureAwait(false);
                }
                catch (Exception e)
                {
                    working = false;
                    log.LogError("Alert delivery stopped ({Reason}). Trying again in {Seconds} seconds.", e is StoreException s ? s.Failure : e.GetType().Name, Retry.TotalSeconds);
                    await Task.Delay(Retry, stop.Token).ConfigureAwait(ConfigureAwaitOptions.SuppressThrowing);
                }
            }
            if (!stoppingToken.IsCancellationRequested && ReferenceEquals(run, Volatile.Read(ref current))) continue;
            await run.Storage.DisposeAsync().ConfigureAwait(false);
            if (stoppingToken.IsCancellationRequested) return;
        }
    }

    private void Observe(DeliveryStep step)
    {
        if (step != DeliveryStep.StorageUnavailable) return;
        long now = Environment.TickCount64, last = Interlocked.Read(ref lastWarning);
        if (now - last > 60_000 && Interlocked.CompareExchange(ref lastWarning, now, last) == last) log.LogWarning("Alert delivery is waiting for the database.");
    }
}

/// <summary>Optional housekeeping. It only counts, unless the operator turned removal on.</summary>
internal sealed class MaintenanceService(MaintenanceConfig config, Guid tenant, AdmittedStorage storage, ILogger<MaintenanceService> log) : BackgroundService
{
    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        await using var owned = storage;
        while (!stoppingToken.IsCancellationRequested)
        {
            try { await RunOnceAsync(stoppingToken).ConfigureAwait(false); }
            catch (StoreException e) { log.LogError("Housekeeping failed ({Reason}). Trying again in {Hours} hours.", e.Failure, config.EveryHours); }
            catch (OperationCanceledException) when (stoppingToken.IsCancellationRequested) { return; }
            await Task.Delay(TimeSpan.FromHours(config.EveryHours), stoppingToken).ConfigureAwait(ConfigureAwaitOptions.SuppressThrowing);
        }
    }

    private async Task RunOnceAsync(CancellationToken ct)
    {
        const int Batch = 500;
        if (config.ExpireHeldAfterDays is { } days)
        {
            long ended = 0;
            for (int n = Batch; n == Batch; ended += n) n = await storage.Store.ExpireHeldAsync(tenant, TimeSpan.FromDays(days), Batch, ct).ConfigureAwait(false);
            log.LogInformation("Housekeeping: stopped waiting to deliver {Count} old alerts without consent. They stay in the inbox.", ended);
        }
        var due = await storage.Store.CountDueRecordsAsync(tenant, ct).ConfigureAwait(false);
        log.LogInformation("Housekeeping: records past their retention period: {Delivered} delivered, {Expired} expired, {Failed} failed, {Consent} consent history, {Deletion} deletion.",
            due.Delivered, due.Expired, due.Failed, due.ConsentHistory, due.DeletionRecords);
        if (!config.RemoveDueRecords) return;
        long removed = 0;
        while (true)
        {
            var n = await storage.Store.RemoveDueRecordsAsync(tenant, Batch, ct).ConfigureAwait(false);
            removed += n.Delivered + n.Expired + n.Failed + n.ConsentHistory + n.DeletionRecords;
            if (n is { Delivered: < Batch, Expired: < Batch, Failed: < Batch, ConsentHistory: < Batch, DeletionRecords: < Batch }) break;
        }
        log.LogInformation("Housekeeping: removed {Count} records.", removed);
    }
}
