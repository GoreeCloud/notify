using System.Collections.Concurrent;
using System.Diagnostics;
using System.Runtime.CompilerServices;
using System.Threading.Channels;

namespace GoreeCloud.Notify.Delivery;

/// <summary>
/// Reaches the recipient's own devices over connections that they opened. The trusted host
/// authenticates each device and supplies the tenant and recipient; nothing here establishes
/// identity. State is held in this process only.
/// </summary>
public sealed class DeviceHub : IDeliveryChannel
{
    public const int MaxDevicesPerRecipient = 8;
    private readonly int maxDevices;
    private readonly object gate = new();
    private readonly Dictionary<(Guid Tenant, Guid Recipient), List<DeviceConnection>> connected = [];
    private readonly ConcurrentDictionary<(Guid Tenant, Guid Recipient, Guid Event, long Generation), TaskCompletionSource<bool>> waiting = new();
    private TaskCompletionSource changed = NewSignal();
    private int total;
    private int rotation;

    public DeviceHub(int maxDevices = 1024)
    {
        ArgumentOutOfRangeException.ThrowIfLessThan(maxDevices, 1);
        ArgumentOutOfRangeException.ThrowIfGreaterThan(maxDevices, 65536);
        this.maxDevices = maxDevices;
    }

    private static TaskCompletionSource NewSignal() => new(TaskCreationOptions.RunContinuationsAsynchronously);

    /// <summary>Register an authenticated device. Reconnecting with the same device ends its
    /// earlier connection. Null means that a limit was reached.</summary>
    public DeviceConnection? Connect(Guid tenant, Guid recipient, Guid device)
    {
        if (tenant == Guid.Empty || recipient == Guid.Empty || device == Guid.Empty)
            throw new ArgumentException("Tenant, recipient and device are required.");
        DeviceConnection? replaced;
        DeviceConnection connection;
        lock (gate)
        {
            var key = (tenant, recipient);
            var devices = connected.GetValueOrDefault(key) ?? [];
            replaced = devices.Find(d => d.Device == device);
            if (replaced is null && (total >= maxDevices || devices.Count >= MaxDevicesPerRecipient)) return null;
            if (replaced is not null) { devices.Remove(replaced); total--; }
            connection = new DeviceConnection(this, tenant, recipient, device);
            devices.Add(connection);
            connected[key] = devices;
            total++;
            changed.TrySetResult();
            changed = NewSignal();
        }
        replaced?.End();
        return connection;
    }

    internal void Remove(DeviceConnection connection)
    {
        lock (gate)
        {
            var key = (connection.Tenant, connection.Recipient);
            if (connected.TryGetValue(key, out var devices) && devices.Remove(connection))
            {
                total--;
                if (devices.Count == 0) connected.Remove(key);
            }
        }
        connection.End();
    }

    private DeviceConnection? Find(Guid tenant, Guid recipient, Guid device)
    {
        lock (gate) return connected.GetValueOrDefault((tenant, recipient))?.Find(d => d.Device == device);
    }

    public bool IsConnected(Guid tenant, Guid recipient, Guid device) => Find(tenant, recipient, device) is not null;

    /// <summary>End a device's connection, for example because it was removed.</summary>
    public void Disconnect(Guid tenant, Guid recipient, Guid device) => Find(tenant, recipient, device)?.Dispose();

    /// <summary>Confirmation that arrived separately from the connection. Only a device that is
    /// connected now can confirm.</summary>
    public bool Confirm(Guid tenant, Guid recipient, Guid device, Guid eventId, long generation)
        => Find(tenant, recipient, device)?.Confirm(eventId, generation) ?? false;

    internal bool Confirm(DeviceConnection connection, Guid eventId, long generation)
        => waiting.TryGetValue((connection.Tenant, connection.Recipient, eventId, generation), out var source) && source.TrySetResult(true);

    public IReadOnlyCollection<Guid> ReadyRecipients(Guid tenant, int limit)
    {
        ArgumentOutOfRangeException.ThrowIfLessThan(limit, 1);
        lock (gate)
        {
            var all = connected.Keys.Where(k => k.Tenant == tenant).Select(k => k.Recipient).Order().ToArray();
            if (all.Length <= limit) return all;
            int start = (int)((uint)rotation % (uint)all.Length);
            rotation = start + limit;
            return Enumerable.Range(0, limit).Select(i => all[(start + i) % all.Length]).ToArray();
        }
    }

    public Task NextChange() { lock (gate) return changed.Task; }

    /// <summary>Offer the event to every connected device. One confirmation is enough. Devices
    /// that took it but never confirmed are disconnected, so a dead connection costs one attempt
    /// at most and later events wait for a working one.</summary>
    public async Task<DeliveryOutcome> SendAsync(OutgoingDelivery delivery, TimeSpan timeout, CancellationToken cancellationToken)
    {
        ArgumentNullException.ThrowIfNull(delivery);
        DeviceConnection[] devices;
        lock (gate) devices = connected.TryGetValue((delivery.Tenant, delivery.Recipient), out var list) ? [.. list] : [];
        if (devices.Length == 0) return DeliveryOutcome.NotSent;
        var key = (delivery.Tenant, delivery.Recipient, delivery.EventId, delivery.Generation);
        var confirmed = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        if (!waiting.TryAdd(key, confirmed)) return DeliveryOutcome.Unconfirmed;
        try
        {
            long deadline = Stopwatch.GetTimestamp() + (long)(timeout.TotalSeconds * Stopwatch.Frequency);
            var offered = devices.Where(d => d.Offer(delivery, deadline)).ToArray();
            // A full queue means the device stopped reading. Drop it rather than wait on it.
            foreach (var stalled in devices.Except(offered)) Remove(stalled);
            if (offered.Length == 0) return DeliveryOutcome.NotSent;
            try
            {
                await confirmed.Task.WaitAsync(timeout, cancellationToken).ConfigureAwait(false);
                return DeliveryOutcome.Confirmed;
            }
            catch (TimeoutException)
            {
                foreach (var silent in offered) Remove(silent);
                return DeliveryOutcome.Unconfirmed;
            }
        }
        finally { waiting.TryRemove(key, out _); }
    }
}

/// <summary>One device's open connection. The host reads events, writes them to the device and
/// passes confirmations back. Dispose it when the device goes away.</summary>
public sealed class DeviceConnection : IDisposable
{
    private const int QueueLength = 16;
    private readonly DeviceHub hub;
    private readonly Channel<(OutgoingDelivery Delivery, long Deadline)> queue =
        Channel.CreateBounded<(OutgoingDelivery, long)>(new BoundedChannelOptions(QueueLength) { FullMode = BoundedChannelFullMode.Wait });

    internal DeviceConnection(DeviceHub hub, Guid tenant, Guid recipient, Guid device)
        => (this.hub, Tenant, Recipient, Device) = (hub, tenant, recipient, device);

    public Guid Tenant { get; }
    public Guid Recipient { get; }
    public Guid Device { get; }

    internal bool Offer(OutgoingDelivery delivery, long deadline) => queue.Writer.TryWrite((delivery, deadline));
    internal void End()
    {
        queue.Writer.TryComplete();
        while (queue.Reader.TryRead(out _)) { }
    }

    /// <summary>Events for this device. The sequence ends when the connection is replaced or
    /// dropped. An event still queued after its confirmation time is skipped, because consent was
    /// checked for that time only.</summary>
    public async IAsyncEnumerable<OutgoingDelivery> ReadAllAsync([EnumeratorCancellation] CancellationToken cancellationToken = default)
    {
        await foreach (var (delivery, deadline) in queue.Reader.ReadAllAsync(cancellationToken).ConfigureAwait(false))
            if (Stopwatch.GetTimestamp() < deadline) yield return delivery;
    }

    /// <summary>The next event, or none when the wait ends first. Open is false once the
    /// connection was replaced or dropped.</summary>
    public async Task<(bool Open, OutgoingDelivery? Delivery)> NextAsync(TimeSpan wait, CancellationToken cancellationToken)
    {
        using var limit = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        limit.CancelAfter(wait);
        try
        {
            while (await queue.Reader.WaitToReadAsync(limit.Token).ConfigureAwait(false))
                while (queue.Reader.TryRead(out var item))
                    if (Stopwatch.GetTimestamp() < item.Deadline) return (true, item.Delivery);
            return (false, null);
        }
        catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested) { return (true, null); }
    }

    /// <summary>False when the event is not awaiting this recipient's confirmation, for example
    /// because it arrived too late. The device may then see the event again.</summary>
    public bool Confirm(Guid eventId, long generation) => hub.Confirm(this, eventId, generation);

    public void Dispose() => hub.Remove(this);
}
