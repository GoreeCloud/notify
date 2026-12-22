using System.Text.Json;
using GoreeCloud.Notify.Postgres;

namespace GoreeCloud.Notify.Delivery;

/// <summary>One consented event for one recipient. EventId is stable across retries, so a
/// device uses it to ignore repeats.</summary>
public sealed record OutgoingDelivery(Guid Tenant, Guid Recipient, Guid EventId, long Generation, string Topic,
    JsonElement Payload, DateTime CreatedUtc, long Sequence, Guid Publisher, string? PublisherName)
{
    // Avoid accidentally logging notification content via record interpolation.
    public override string ToString() => "OutgoingDelivery { content redacted }";
}

public enum DeliveryOutcome
{
    /// <summary>A device confirmed the event.</summary>
    Confirmed,
    /// <summary>Certainly nothing was handed over. The attempt is given back.</summary>
    NotSent,
    /// <summary>Refused, or handed over without confirmation. The attempt counts.</summary>
    Unconfirmed
}

/// <summary>A way to reach recipients. Implementations never throw for ordinary delivery failure.</summary>
public interface IDeliveryChannel
{
    /// <summary>At most limit recipients that can be reached now. Rotate when there are more.</summary>
    IReadOnlyCollection<Guid> ReadyRecipients(Guid tenant, int limit);
    /// <summary>A task that completes when another recipient may have become ready. Take it before
    /// calling ReadyRecipients so that no change is missed.</summary>
    Task NextChange();
    Task<DeliveryOutcome> SendAsync(OutgoingDelivery delivery, TimeSpan timeout, CancellationToken cancellationToken);
}

/// <summary>The worker's view of storage. Kept narrow so that the worker cannot publish or read inboxes.</summary>
public interface IDeliveryStore
{
    Task<DeliveryLease?> ClaimAsync(Guid tenant, int seconds, IReadOnlyCollection<Guid> recipients, CancellationToken ct);
    Task<PreparedDelivery?> PrepareAsync(Guid tenant, DeliveryLease lease, CancellationToken ct);
    Task<bool> FinishAsync(Guid tenant, DeliveryLease lease, bool confirmed, int delaySeconds, CancellationToken ct);
    Task<bool> ReleaseAsync(Guid tenant, DeliveryLease lease, CancellationToken ct);
    Task<int> ReapAsync(Guid tenant, int limit, CancellationToken ct);
}

/// <summary>Accepts only storage admitted with the worker capability.</summary>
public sealed class AdmittedDeliveryStore : IDeliveryStore
{
    private readonly ScopedStore store;
    public AdmittedDeliveryStore(AdmittedStorage storage)
    {
        ArgumentNullException.ThrowIfNull(storage);
        if (storage.Capability != StorageCapability.Worker)
            throw new ArgumentException("Worker storage is required.", nameof(storage));
        store = storage.Store;
    }
    public Task<DeliveryLease?> ClaimAsync(Guid tenant, int seconds, IReadOnlyCollection<Guid> recipients, CancellationToken ct)
        => store.ClaimDeliveryAsync(tenant, seconds, recipients, ct);
    public Task<PreparedDelivery?> PrepareAsync(Guid tenant, DeliveryLease lease, CancellationToken ct)
        => store.PrepareDeliveryAsync(tenant, lease.Recipient, lease.EventId, lease.Generation, ct);
    public Task<bool> FinishAsync(Guid tenant, DeliveryLease lease, bool confirmed, int delaySeconds, CancellationToken ct)
        => store.FinishAsync(tenant, lease.Recipient, lease.EventId, lease.Generation, confirmed, delaySeconds, ct);
    public Task<bool> ReleaseAsync(Guid tenant, DeliveryLease lease, CancellationToken ct)
        => store.ReleaseDeliveryAsync(tenant, lease.Recipient, lease.EventId, lease.Generation, ct);
    public Task<int> ReapAsync(Guid tenant, int limit, CancellationToken ct) => store.ReapAsync(tenant, limit, ct);
}
