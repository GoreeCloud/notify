using System.Text;
using System.Text.Json;
using Npgsql;
using NpgsqlTypes;
using GoreeCloud.Notify;

namespace GoreeCloud.Notify.Postgres;

public sealed record Publication(Guid EventId, long Sequence, bool Created);
public sealed record NotificationEvent(Guid EventId, long Sequence, string Topic, JsonElement Payload, DateTime CreatedUtc,
    Guid Publisher, string? PublisherName);
public sealed record DeliveryLease(Guid Recipient, Guid EventId, long Generation, int Attempts);
public sealed record PreparedDelivery(string Topic, JsonElement Payload, DateTime CreatedUtc, long Sequence,
    Guid Publisher, string? PublisherName)
{
    // Avoid accidentally logging notification content via record interpolation.
    public override string ToString() => "PreparedDelivery { content redacted }";
}
/// <summary>One publisher and topic the recipient can decide about. PublisherName is null when the
/// operator has not named the publisher; consent cannot be granted until they do.</summary>
public sealed record ConsentSource(Guid Publisher, string? PublisherName, string Topic, bool Enabled,
    DateTime? AllowSinceUtc, bool CanEnable, bool DuringQuietHours);
public sealed record ConsentChange(string? PublisherName, bool Enabled, DateTime? AllowSinceUtc, bool Changed, bool DuringQuietHours);
/// <summary>One daily period in the recipient's own time zone, exact to the minute. It may cross midnight.</summary>
public sealed record QuietHours(TimeOnly Start, TimeOnly End, string TimeZone);
/// <summary>Records past their retention period, by kind. Never includes inbox events.</summary>
public sealed record CleanupCounts(long Delivered, long Expired, long Failed, long ConsentHistory, long DeletionRecords);
/// <summary>One of the recipient's registered devices. The ID identifies it; it is not a credential.</summary>
public sealed record RegisteredDevice(Guid Device, string Name, DateTime RegisteredUtc, DateTime? LastSeenUtc);
public sealed record DeviceRegistration(bool Created, DateTime RegisteredUtc);
/// <summary>Created is false when the same person asked again within a few seconds and gets the earlier alert.</summary>
public sealed record TestAlert(Guid EventId, long Sequence, DateTime CreatedUtc, bool Created);
public enum StoreFailure { Denied, Invalid, Conflict, Unavailable, Unexpected, NotFound, Limited }

/// <summary>Public-safe error category. Never retains SQL, payload, connection string or server error detail.</summary>
public sealed class StoreException(StoreFailure failure) : Exception("Notify store operation failed: " + failure)
{
    public StoreFailure Failure { get; } = failure;
}

/// <summary>
/// Internal adapter using a trusted, capability-specific data source supplied by its host.
/// Does not establish application identity, create roles, grant permissions or retry ambiguous writes.
/// </summary>
public sealed class ScopedStore(NpgsqlDataSource dataSource)
{
    private readonly NpgsqlDataSource source = dataSource ?? throw new ArgumentNullException(nameof(dataSource));
    private static readonly UTF8Encoding Utf8 = new(false, true);
    private const int MaxPayloadDepth = 32;
    private static readonly JsonDocumentOptions PayloadOptions = new()
    {
        MaxDepth = MaxPayloadDepth, AllowDuplicateProperties = false
    };

    private static string ValidatePayload(JsonElement payload)
    {
        try
        {
            Require(payload.ValueKind == JsonValueKind.Object);
            string json = payload.GetRawText();
            Require(json.Length <= 16384 && ByteCount(json) <= 16384 && !json.Contains('\0'));
            // Reject duplicate decoded property names before PostgreSQL JSONB silently normalizes them.
            using var parsed = JsonDocument.Parse(json, PayloadOptions);
            return json;
        }
        catch (JsonException) { throw new StoreException(StoreFailure.Invalid); }
        catch (ObjectDisposedException) { throw new StoreException(StoreFailure.Invalid); }
    }

    private static void Require(bool condition)
    {
        if (!condition) throw new StoreException(StoreFailure.Invalid);
    }

    private static void CheckScope(Guid tenant, Guid recipient)
        => Require(tenant != Guid.Empty && recipient != Guid.Empty);

    private static int ByteCount(string value)
    {
        try { return Utf8.GetByteCount(value); }
        catch (EncoderFallbackException) { throw new StoreException(StoreFailure.Invalid); }
    }

    private NpgsqlCommand Command(string sql, params (NpgsqlDbType Type, object Value)[] parameters)
    {
        var cmd = source.CreateCommand(sql);
        cmd.CommandTimeout = 10;
        foreach (var p in parameters) cmd.Parameters.Add(new NpgsqlParameter { NpgsqlDbType = p.Type, Value = p.Value });
        return cmd;
    }

    private static async Task<T> Execute<T>(Func<Task<T>> action, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        try { return await action().ConfigureAwait(false); }
        catch (PostgresException e) when (!ct.IsCancellationRequested)
        {
            throw new StoreException(e.SqlState switch
            {
                "42501" => StoreFailure.Denied,
                "22023" or "23514" or "22P02" or "22021" or "22P05" or "22003" => StoreFailure.Invalid,
                "23505" => StoreFailure.Conflict,
                "P0002" => StoreFailure.NotFound,
                "53400" => StoreFailure.Limited,
                "57P01" or "57P02" or "57P03" or "57014" or "40001" or "40P01" or "55P03" => StoreFailure.Unavailable,
                _ when e.SqlState.StartsWith("08", StringComparison.Ordinal) => StoreFailure.Unavailable,
                _ => StoreFailure.Unexpected
            });
        }
        catch (NpgsqlException) { ct.ThrowIfCancellationRequested(); throw new StoreException(StoreFailure.Unavailable); }
        catch (TimeoutException) { ct.ThrowIfCancellationRequested(); throw new StoreException(StoreFailure.Unavailable); }
        catch (JsonException) { throw new StoreException(StoreFailure.Unexpected); }
    }

    public Task<Publication> PublishAsync(Guid tenant, Guid recipient, string key, string topic, JsonElement payload, CancellationToken ct = default)
    {
        CheckScope(tenant, recipient);
        Require(key is { Length: > 0 and <= 128 } && !key.Contains('\0') && ByteCount(key) <= 128);
        Require(Routing.IsValid(topic));
        string json = ValidatePayload(payload);
        return Execute(async () =>
        {
            await using var cmd = Command("SELECT event_id,seq,created FROM notify_access.publish($1,$2,$3,$4,$5)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Uuid, recipient), (NpgsqlDbType.Text, key!),
                (NpgsqlDbType.Text, topic), (NpgsqlDbType.Jsonb, json));
            await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            if (!await reader.ReadAsync(ct).ConfigureAwait(false)) throw new StoreException(StoreFailure.Unexpected);
            return new Publication(reader.GetGuid(0), reader.GetInt64(1), reader.GetBoolean(2));
        }, ct);
    }

    public Task<IReadOnlyList<NotificationEvent>> ReplayAsync(Guid tenant, Guid recipient, long after, int limit, CancellationToken ct = default)
    {
        CheckScope(tenant, recipient);
        Require(after >= 0 && limit is >= 1 and <= 100);
        return Execute<IReadOnlyList<NotificationEvent>>(async () =>
        {
            await using var cmd = Command("SELECT event_id,seq,topic,payload,created_at,publisher,publisher_name FROM notify_access.replay($1,$2,$3,$4)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Uuid, recipient), (NpgsqlDbType.Bigint, after), (NpgsqlDbType.Integer, limit));
            await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            var events = new List<NotificationEvent>(limit);
            while (await reader.ReadAsync(ct).ConfigureAwait(false))
            {
                using var json = JsonDocument.Parse(reader.GetString(3), PayloadOptions);
                events.Add(new(reader.GetGuid(0), reader.GetInt64(1), reader.GetString(2), json.RootElement.Clone(), reader.GetDateTime(4),
                    reader.GetGuid(5), reader.IsDBNull(6) ? null : reader.GetString(6)));
            }
            return events;
        }, ct);
    }

    /// <summary>Permanently delete the recipient's own events and stop their pending delivery.
    /// Returns how many existed. Unknown or already deleted IDs are ignored, so retrying is safe.</summary>
    public Task<int> DeleteEventsAsync(Guid tenant, Guid recipient, IReadOnlyCollection<Guid> eventIds, CancellationToken ct = default)
    {
        CheckScope(tenant, recipient);
        Require(eventIds is { Count: >= 1 and <= 100 });
        var ids = eventIds.ToArray();
        return Execute(async () =>
        {
            await using var cmd = Command("SELECT notify_access.delete_events($1,$2,$3)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Uuid, recipient), (NpgsqlDbType.Array | NpgsqlDbType.Uuid, ids));
            return (int)(await cmd.ExecuteScalarAsync(ct).ConfigureAwait(false) ?? throw new StoreException(StoreFailure.Unexpected));
        }, ct);
    }

    /// <summary>Publishers and topics this recipient can decide about. The cursor is the last
    /// publisher and topic of the previous page; pass both or neither.</summary>
    public Task<IReadOnlyList<ConsentSource>> ListConsentAsync(Guid tenant, Guid recipient, Guid? afterPublisher,
        string? afterTopic, int limit, CancellationToken ct = default)
    {
        CheckScope(tenant, recipient);
        Require(limit is >= 1 and <= 100 && afterPublisher.HasValue == afterTopic is not null);
        Require(afterTopic is null || (afterTopic.Length <= 255 && !afterTopic.Contains('\0') && ByteCount(afterTopic) <= 255));
        return Execute<IReadOnlyList<ConsentSource>>(async () =>
        {
            await using var cmd = Command("SELECT publisher,publisher_name,topic,enabled,allow_since,can_enable,during_quiet FROM notify_access.list_delivery_consent($1,$2,$3,$4,$5)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Uuid, recipient), (NpgsqlDbType.Uuid, (object?)afterPublisher ?? DBNull.Value),
                (NpgsqlDbType.Text, (object?)afterTopic ?? DBNull.Value), (NpgsqlDbType.Integer, limit));
            await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            var sources = new List<ConsentSource>(limit);
            while (await reader.ReadAsync(ct).ConfigureAwait(false))
                sources.Add(new(reader.GetGuid(0), reader.IsDBNull(1) ? null : reader.GetString(1), reader.GetString(2),
                    reader.GetBoolean(3), reader.IsDBNull(4) ? null : reader.GetDateTime(4), reader.GetBoolean(5), reader.GetBoolean(6)));
            return sources;
        }, ct);
    }

    /// <summary>Grant or revoke delivery consent. Granting covers events from now on only.
    /// NotFound means the publisher is unknown, withdrawn or unnamed.</summary>
    /// <param name="duringQuietHours">Whether this source may deliver during quiet hours. Null keeps the choice.</param>
    public Task<ConsentChange> SetConsentAsync(Guid tenant, Guid recipient, Guid publisher, string topic, bool enabled,
        bool? duringQuietHours = null, CancellationToken ct = default)
    {
        CheckScope(tenant, recipient);
        Require(publisher != Guid.Empty && Routing.IsValid(topic) && (enabled || duringQuietHours is not true));
        return Execute(async () =>
        {
            await using var cmd = Command("SELECT publisher_name,enabled,allow_since,changed,during_quiet FROM notify_access.set_delivery_consent($1,$2,$3,$4,$5,$6)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Uuid, recipient), (NpgsqlDbType.Uuid, publisher),
                (NpgsqlDbType.Text, topic), (NpgsqlDbType.Boolean, enabled), (NpgsqlDbType.Boolean, (object?)duringQuietHours ?? DBNull.Value));
            await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            if (!await reader.ReadAsync(ct).ConfigureAwait(false)) throw new StoreException(StoreFailure.Unexpected);
            return new ConsentChange(reader.IsDBNull(0) ? null : reader.GetString(0), reader.GetBoolean(1),
                reader.IsDBNull(2) ? null : reader.GetDateTime(2), reader.GetBoolean(3), reader.GetBoolean(4));
        }, ct);
    }

    /// <summary>The recipient's quiet hours and whether it is quiet now. Null when they are off.</summary>
    public Task<(QuietHours Hours, bool QuietNow)?> GetQuietHoursAsync(Guid tenant, Guid recipient, CancellationToken ct = default)
    {
        CheckScope(tenant, recipient);
        return Execute<(QuietHours, bool)?>(async () =>
        {
            await using var cmd = Command("SELECT starts,ends,zone,quiet_now FROM notify_access.get_quiet_hours($1,$2)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Uuid, recipient));
            await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            if (!await reader.ReadAsync(ct).ConfigureAwait(false)) return null;
            return (new QuietHours(Minute(reader.GetInt32(0)), Minute(reader.GetInt32(1)), reader.GetString(2)), reader.GetBoolean(3));
        }, ct);
        static TimeOnly Minute(int value) => new(value / 60, value % 60);
    }

    /// <summary>Set quiet hours. Returns whether it is quiet now. Invalid also means an unknown time zone.</summary>
    public Task<bool> SetQuietHoursAsync(Guid tenant, Guid recipient, QuietHours hours, CancellationToken ct = default)
    {
        CheckScope(tenant, recipient);
        Require(hours is { TimeZone.Length: >= 1 and <= 64 } && !hours.TimeZone.Contains('\0') && ByteCount(hours.TimeZone) <= 64);
        Require(Whole(hours.Start) && Whole(hours.End) && hours.Start != hours.End);
        return Flag("SELECT notify_access.set_quiet_hours($1,$2,$3,$4,$5)", ct, (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Uuid, recipient),
            (NpgsqlDbType.Integer, hours.Start.Hour * 60 + hours.Start.Minute), (NpgsqlDbType.Integer, hours.End.Hour * 60 + hours.End.Minute),
            (NpgsqlDbType.Text, hours.TimeZone));
        static bool Whole(TimeOnly value) => value.Ticks % TimeSpan.TicksPerMinute == 0;
    }

    /// <summary>Turn quiet hours off and delete the stored times. False when they were off.</summary>
    public Task<bool> ClearQuietHoursAsync(Guid tenant, Guid recipient, CancellationToken ct = default)
    {
        CheckScope(tenant, recipient);
        return Flag("SELECT notify_access.clear_quiet_hours($1,$2)", ct, (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Uuid, recipient));
    }

    private Task<bool> Flag(string sql, CancellationToken ct, params (NpgsqlDbType Type, object Value)[] parameters) => Execute(async () =>
    {
        await using var cmd = Command(sql, parameters);
        return (bool)(await cmd.ExecuteScalarAsync(ct).ConfigureAwait(false) ?? throw new StoreException(StoreFailure.Unexpected));
    }, ct);

    /// <summary>Register or rename one of the recipient's devices. NotFound means that the ID was
    /// removed and cannot return; Conflict means that the recipient has too many devices.</summary>
    public Task<DeviceRegistration> RegisterDeviceAsync(Guid tenant, Guid recipient, Guid device, string name, CancellationToken ct = default)
    {
        CheckScope(tenant, recipient);
        Require(device != Guid.Empty && name is { Length: >= 1 and <= 120 } && !name.Contains('\0') && ByteCount(name) <= 240);
        return Execute(async () =>
        {
            await using var cmd = Command("SELECT created,registered_at FROM notify_access.register_device($1,$2,$3,$4)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Uuid, recipient), (NpgsqlDbType.Uuid, device), (NpgsqlDbType.Text, name));
            await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            if (!await reader.ReadAsync(ct).ConfigureAwait(false)) throw new StoreException(StoreFailure.Unexpected);
            return new DeviceRegistration(reader.GetBoolean(0), reader.GetDateTime(1));
        }, ct);
    }

    public Task<IReadOnlyList<RegisteredDevice>> ListDevicesAsync(Guid tenant, Guid recipient, CancellationToken ct = default)
    {
        CheckScope(tenant, recipient);
        return Execute<IReadOnlyList<RegisteredDevice>>(async () =>
        {
            await using var cmd = Command("SELECT device,display_name,registered_at,last_seen_at FROM notify_access.list_devices($1,$2)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Uuid, recipient));
            await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            var devices = new List<RegisteredDevice>();
            while (await reader.ReadAsync(ct).ConfigureAwait(false))
                devices.Add(new(reader.GetGuid(0), reader.GetString(1), reader.GetDateTime(2), reader.IsDBNull(3) ? null : reader.GetDateTime(3)));
            return devices;
        }, ct);
    }

    /// <summary>Remove a device for good. False when it was not registered.</summary>
    public Task<bool> RevokeDeviceAsync(Guid tenant, Guid recipient, Guid device, CancellationToken ct = default)
        => DeviceCall("SELECT notify_access.revoke_device($1,$2,$3)", tenant, recipient, device, ct);

    /// <summary>Send one fixed, harmless alert to the recipient's own devices. Limited means that they asked too
    /// often; NotFound means that an operator's own source already uses Notify's name.</summary>
    public Task<TestAlert> SendTestAlertAsync(Guid tenant, Guid recipient, CancellationToken ct = default)
    {
        CheckScope(tenant, recipient);
        return Execute(async () =>
        {
            await using var cmd = Command("SELECT event_id,seq,created_at,created FROM notify_access.send_test_alert($1,$2)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Uuid, recipient));
            await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            if (!await reader.ReadAsync(ct).ConfigureAwait(false)) throw new StoreException(StoreFailure.Unexpected);
            return new TestAlert(reader.GetGuid(0), reader.GetInt64(1), reader.GetDateTime(2), reader.GetBoolean(3));
        }, ct);
    }

    /// <summary>Record that a device is connected. False when it may not receive any more.</summary>
    public Task<bool> DeviceSeenAsync(Guid tenant, Guid recipient, Guid device, CancellationToken ct = default)
        => DeviceCall("SELECT notify_access.device_seen($1,$2,$3)", tenant, recipient, device, ct);

    private Task<bool> DeviceCall(string sql, Guid tenant, Guid recipient, Guid device, CancellationToken ct)
    {
        CheckScope(tenant, recipient);
        Require(device != Guid.Empty);
        return Flag(sql, ct, (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Uuid, recipient), (NpgsqlDbType.Uuid, device));
    }

    /// <summary>Claim for any recipient in the tenant. Missing or disabled consent leaves the event pending with
    /// its retry budget intact.</summary>
    public Task<DeliveryLease?> ClaimDeliveryAsync(Guid tenant, int seconds, CancellationToken ct = default)
    {
        Require(tenant != Guid.Empty && seconds is >= 5 and <= 300);
        return Execute<DeliveryLease?>(async () =>
        {
            await using var cmd = Command("SELECT recipient,event_id,generation,attempts FROM notify_access.claim_delivery($1,$2)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Integer, seconds));
            await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            return await reader.ReadAsync(ct).ConfigureAwait(false)
                ? new DeliveryLease(reader.GetGuid(0), reader.GetGuid(1), reader.GetInt64(2), reader.GetInt32(3)) : null;
        }, ct);
    }

    /// <summary>Claim only for the given recipients. A sender for connected devices uses this so
    /// that events for offline devices keep their retry budget.</summary>
    public Task<DeliveryLease?> ClaimDeliveryAsync(Guid tenant, int seconds, IReadOnlyCollection<Guid> recipients, CancellationToken ct = default)
    {
        Require(tenant != Guid.Empty && seconds is >= 5 and <= 300 && recipients is { Count: >= 1 and <= 256 });
        var ids = recipients.ToArray();
        Require(ids.Length is >= 1 and <= 256 && !ids.Contains(Guid.Empty));
        return Execute<DeliveryLease?>(async () =>
        {
            await using var cmd = Command("SELECT recipient,event_id,generation,attempts FROM notify_access.claim_delivery($1,$2,$3)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Integer, seconds), (NpgsqlDbType.Array | NpgsqlDbType.Uuid, ids));
            await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            return await reader.ReadAsync(ct).ConfigureAwait(false)
                ? new DeliveryLease(reader.GetGuid(0), reader.GetGuid(1), reader.GetInt64(2), reader.GetInt32(3)) : null;
        }, ct);
    }

    /// <summary>Return a live owned lease and its attempt when nothing was handed to a device.
    /// Never call this after any byte may have left; use FinishAsync for unknown outcomes.</summary>
    public Task<bool> ReleaseDeliveryAsync(Guid tenant, Guid recipient, Guid eventId, long generation, CancellationToken ct = default)
    {
        CheckScope(tenant, recipient);
        Require(eventId != Guid.Empty && generation > 0);
        return Execute(async () =>
        {
            await using var cmd = Command("SELECT notify_access.release_delivery($1,$2,$3,$4)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Uuid, recipient), (NpgsqlDbType.Uuid, eventId), (NpgsqlDbType.Bigint, generation));
            return (bool)(await cmd.ExecuteScalarAsync(ct).ConfigureAwait(false) ?? throw new StoreException(StoreFailure.Unexpected));
        }, ct);
    }

    /// <summary>Fetch content only for a live owned lease with current delivery consent.
    /// Null means no authorized payload; never send when null. Consent cannot recall bytes
    /// already handed off, and no external provider operation occurs in this method.</summary>
    public Task<PreparedDelivery?> PrepareDeliveryAsync(Guid tenant, Guid recipient, Guid eventId,
        long generation, CancellationToken ct = default)
    {
        CheckScope(tenant, recipient);
        Require(eventId != Guid.Empty && generation > 0);
        return Execute<PreparedDelivery?>(async () =>
        {
            await using var cmd = Command("SELECT topic,payload,created_at,seq,publisher,publisher_name FROM notify_access.prepare_delivery($1,$2,$3,$4)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Uuid, recipient), (NpgsqlDbType.Uuid, eventId), (NpgsqlDbType.Bigint, generation));
            await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            if (!await reader.ReadAsync(ct).ConfigureAwait(false)) return null;
            using var json = JsonDocument.Parse(reader.GetString(1), PayloadOptions);
            return new PreparedDelivery(reader.GetString(0), json.RootElement.Clone(), reader.GetDateTime(2),
                reader.GetInt64(3), reader.GetGuid(4), reader.IsDBNull(5) ? null : reader.GetString(5));
        }, ct);
    }

    public Task<bool> FinishAsync(Guid tenant, Guid recipient, Guid eventId, long generation, bool dispatched, int delaySeconds, CancellationToken ct = default)
    {
        CheckScope(tenant, recipient);
        Require(eventId != Guid.Empty && generation > 0 && delaySeconds is >= 0 and <= 3600 && (dispatched || delaySeconds > 0));
        return Execute(async () =>
        {
            await using var cmd = Command("SELECT notify_access.finish($1,$2,$3,$4,$5,$6)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Uuid, recipient), (NpgsqlDbType.Uuid, eventId),
                (NpgsqlDbType.Bigint, generation), (NpgsqlDbType.Boolean, dispatched), (NpgsqlDbType.Integer, delaySeconds));
            return (bool)(await cmd.ExecuteScalarAsync(ct).ConfigureAwait(false) ?? throw new StoreException(StoreFailure.Unexpected));
        }, ct);
    }

    /// <summary>End delivery for events older than minAge that current consent does not cover.
    /// Returns how many changed; repeat until it returns less than limit. Events stay in the inbox.</summary>
    public Task<int> ExpireHeldAsync(Guid tenant, TimeSpan minAge, int limit, CancellationToken ct = default)
    {
        Require(tenant != Guid.Empty && limit is >= 1 and <= 1000);
        Require(minAge >= TimeSpan.FromHours(1) && minAge <= TimeSpan.FromDays(365));
        return Execute(async () =>
        {
            await using var cmd = Command("SELECT notify_access.expire_held($1,$2,$3)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Integer, (int)Math.Ceiling(minAge.TotalSeconds)), (NpgsqlDbType.Integer, limit));
            return (int)(await cmd.ExecuteScalarAsync(ct).ConfigureAwait(false) ?? throw new StoreException(StoreFailure.Unexpected));
        }, ct);
    }

    /// <summary>Count everything past its fixed retention period. Removes nothing.</summary>
    public Task<CleanupCounts> CountDueRecordsAsync(Guid tenant, CancellationToken ct = default) => Purge(tenant, 1, false, ct);

    /// <summary>Permanently remove up to limit records of each kind past their fixed retention period.
    /// Repeat until every count is below limit. Inbox events are never removed.</summary>
    public Task<CleanupCounts> RemoveDueRecordsAsync(Guid tenant, int limit, CancellationToken ct = default) => Purge(tenant, limit, true, ct);

    private Task<CleanupCounts> Purge(Guid tenant, int limit, bool apply, CancellationToken ct)
    {
        Require(tenant != Guid.Empty && limit is >= 1 and <= 1000);
        return Execute(async () =>
        {
            await using var cmd = Command("SELECT delivered,expired,failed,consent_history,deletion_records FROM notify_access.purge_records($1,$2,$3)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Integer, limit), (NpgsqlDbType.Boolean, apply));
            await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            if (!await reader.ReadAsync(ct).ConfigureAwait(false)) throw new StoreException(StoreFailure.Unexpected);
            return new CleanupCounts(reader.GetInt64(0), reader.GetInt64(1), reader.GetInt64(2), reader.GetInt64(3), reader.GetInt64(4));
        }, ct);
    }

    public Task<int> ReapAsync(Guid tenant, int limit, CancellationToken ct = default)
    {
        Require(tenant != Guid.Empty && limit is >= 1 and <= 100);
        return Execute(async () =>
        {
            await using var cmd = Command("SELECT notify_access.reap($1,$2)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Integer, limit));
            return (int)(await cmd.ExecuteScalarAsync(ct).ConfigureAwait(false) ?? throw new StoreException(StoreFailure.Unexpected));
        }, ct);
    }
}
