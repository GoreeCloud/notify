using System.Diagnostics;
using GoreeCloud.Notify.Postgres;

namespace GoreeCloud.Notify.Delivery;

public sealed record DeliveryWorkerOptions
{
    public int LeaseSeconds { get; init; } = 30;
    /// <summary>How long a device has to confirm. At least ten seconds shorter than the lease.</summary>
    public TimeSpan ConfirmTimeout { get; init; } = TimeSpan.FromSeconds(10);
    /// <summary>How often to look for new events while devices are connected.</summary>
    public TimeSpan PollInterval { get; init; } = TimeSpan.FromSeconds(2);
    public int Concurrency { get; init; } = 2;
}

/// <summary>What one pass did. Carries no content and no identifiers, so it is safe to count.</summary>
public enum DeliveryStep
{
    /// <summary>No device is connected, or nothing is due for the connected ones.</summary>
    Idle,
    Delivered,
    /// <summary>A device confirmed, but the result could not be stored. It may see the event again.</summary>
    DeliveredUnrecorded,
    /// <summary>Consent or the lease ended before sending. Nothing was sent.</summary>
    Withheld,
    /// <summary>The device went away before the handover. The attempt was given back.</summary>
    NotSent,
    /// <summary>Handed over without confirmation. Tried again later, up to five attempts in all.</summary>
    Unconfirmed,
    StorageUnavailable
}

/// <summary>
/// Moves consented events for one tenant from storage to a channel. Order is not guaranteed;
/// devices order by creation time and ignore repeated event IDs. No channel I/O happens inside
/// a database transaction.
/// </summary>
public sealed class DeliveryWorker
{
    private static readonly int[] RetrySeconds = [5, 30, 120, 600];
    private static readonly TimeSpan RecordTimeout = TimeSpan.FromSeconds(3);
    private static readonly TimeSpan LeaseMargin = TimeSpan.FromSeconds(5);
    private static readonly TimeSpan ReapInterval = TimeSpan.FromMinutes(1);
    private readonly IDeliveryStore store;
    private readonly IDeliveryChannel channel;
    private readonly Guid tenant;
    private readonly DeliveryWorkerOptions options;
    private readonly Action<DeliveryStep>? observer;

    /// <param name="observer">Called after each pass, possibly from several threads at once. Must not throw.</param>
    public DeliveryWorker(IDeliveryStore store, IDeliveryChannel channel, Guid tenant, DeliveryWorkerOptions? options = null,
        Action<DeliveryStep>? observer = null)
    {
        ArgumentNullException.ThrowIfNull(store);
        ArgumentNullException.ThrowIfNull(channel);
        if (tenant == Guid.Empty) throw new ArgumentException("A tenant is required.", nameof(tenant));
        options ??= new DeliveryWorkerOptions();
        if (options.LeaseSeconds is < 15 or > 300 || options.Concurrency is < 1 or > 16
            || options.ConfirmTimeout < TimeSpan.FromMilliseconds(100)
            || options.ConfirmTimeout > TimeSpan.FromSeconds(options.LeaseSeconds - 10)
            || options.PollInterval < TimeSpan.FromMilliseconds(100) || options.PollInterval > TimeSpan.FromMinutes(1))
            throw new ArgumentException("Delivery options are out of range.", nameof(options));
        (this.store, this.channel, this.tenant, this.options, this.observer) = (store, channel, tenant, options, observer);
    }

    /// <summary>Runs until cancelled. Throws if storage refuses this worker, because its grant is
    /// missing or was revoked and retrying cannot help.</summary>
    public async Task RunAsync(CancellationToken cancellationToken)
    {
        using var stop = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        var loops = Enumerable.Range(0, options.Concurrency).Select(_ => LoopAsync(stop.Token)).Append(ReapAsync(stop.Token)).ToArray();
        await Task.WhenAny(loops).ConfigureAwait(false);
        await stop.CancelAsync().ConfigureAwait(false);
        try { await Task.WhenAll(loops).ConfigureAwait(false); }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested) { }
    }

    private async Task LoopAsync(CancellationToken ct)
    {
        while (true)
        {
            ct.ThrowIfCancellationRequested();
            var change = channel.NextChange();
            var step = await RunOnceAsync(ct).ConfigureAwait(false);
            observer?.Invoke(step);
            if (step is DeliveryStep.Delivered or DeliveryStep.DeliveredUnrecorded or DeliveryStep.Unconfirmed) continue;
            if (step == DeliveryStep.StorageUnavailable) { await Task.Delay(options.PollInterval, ct).ConfigureAwait(false); continue; }
            try { await change.WaitAsync(options.PollInterval, ct).ConfigureAwait(false); }
            catch (TimeoutException) { }
        }
    }

    // Leases that ran out on the last attempt have no other way to reach their final state.
    private async Task ReapAsync(CancellationToken ct)
    {
        while (true)
        {
            try { while (await store.ReapAsync(tenant, 100, ct).ConfigureAwait(false) == 100) { } }
            catch (StoreException e) when (e.Failure != StoreFailure.Denied) { observer?.Invoke(DeliveryStep.StorageUnavailable); }
            await Task.Delay(ReapInterval, ct).ConfigureAwait(false);
        }
    }

    /// <summary>One claim, check, send and record. Exposed for hosts that schedule their own passes.</summary>
    public async Task<DeliveryStep> RunOnceAsync(CancellationToken cancellationToken)
    {
        var ready = channel.ReadyRecipients(tenant, 256);
        if (ready.Count == 0) return DeliveryStep.Idle;
        long started = Stopwatch.GetTimestamp();
        DeliveryLease? lease;
        try { lease = await store.ClaimAsync(tenant, options.LeaseSeconds, ready, cancellationToken).ConfigureAwait(false); }
        catch (StoreException e) when (e.Failure != StoreFailure.Denied) { return DeliveryStep.StorageUnavailable; }
        if (lease is null) return DeliveryStep.Idle;

        PreparedDelivery? content;
        try { content = await store.PrepareAsync(tenant, lease, cancellationToken).ConfigureAwait(false); }
        catch (Exception e) when (e is StoreException or OperationCanceledException)
        {
            await ReleaseAsync(lease).ConfigureAwait(false);
            if (e is StoreException { Failure: not StoreFailure.Denied }) return DeliveryStep.StorageUnavailable;
            throw;
        }
        bool tooLate = Stopwatch.GetElapsedTime(started) + options.ConfirmTimeout + LeaseMargin > TimeSpan.FromSeconds(options.LeaseSeconds);
        if (content is null || tooLate)
        {
            await ReleaseAsync(lease).ConfigureAwait(false);
            return DeliveryStep.Withheld;
        }

        DeliveryOutcome outcome;
        try
        {
            outcome = await channel.SendAsync(new OutgoingDelivery(tenant, lease.Recipient, lease.EventId, lease.Generation,
                content.Topic, content.Payload, content.CreatedUtc, content.Sequence, content.Publisher, content.PublisherName), options.ConfirmTimeout, cancellationToken).ConfigureAwait(false);
        }
        // The content may have left. Counting the attempt is the only safe reading, also for a
        // channel fault, whose details could contain content and are not passed on.
        catch (Exception) { outcome = DeliveryOutcome.Unconfirmed; }

        switch (outcome)
        {
            case DeliveryOutcome.Confirmed:
                return await FinishAsync(lease, true, 0).ConfigureAwait(false) ? DeliveryStep.Delivered : DeliveryStep.DeliveredUnrecorded;
            case DeliveryOutcome.NotSent:
                await ReleaseAsync(lease).ConfigureAwait(false);
                return DeliveryStep.NotSent;
            default:
                await FinishAsync(lease, false, RetrySeconds[Math.Clamp(lease.Attempts - 1, 0, RetrySeconds.Length - 1)]).ConfigureAwait(false);
                return DeliveryStep.Unconfirmed;
        }
    }

    // Recording ignores the caller's cancellation: a stopping worker still stores what happened.
    // If it fails, the lease expires and the attempt stays counted.
    private async Task<bool> FinishAsync(DeliveryLease lease, bool confirmed, int delay)
    {
        for (int attempt = 0; attempt < 2; attempt++)
        {
            using var limit = new CancellationTokenSource(RecordTimeout);
            try { return await store.FinishAsync(tenant, lease, confirmed, delay, limit.Token).ConfigureAwait(false); }
            catch (Exception e) when (e is StoreException or OperationCanceledException) { }
        }
        return false;
    }

    private async Task ReleaseAsync(DeliveryLease lease)
    {
        using var limit = new CancellationTokenSource(RecordTimeout);
        try { await store.ReleaseAsync(tenant, lease, limit.Token).ConfigureAwait(false); }
        catch (Exception e) when (e is StoreException or OperationCanceledException) { }
    }
}
