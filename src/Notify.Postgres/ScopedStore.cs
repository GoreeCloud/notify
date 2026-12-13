using System.Text;
using System.Text.Json;
using Npgsql;
using NpgsqlTypes;
using GoreeCloud.Notify;

namespace GoreeCloud.Notify.Postgres;

public sealed record Publication(Guid EventId, long Sequence, bool Created);
public sealed record NotificationEvent(Guid EventId, long Sequence, string Topic, JsonElement Payload, DateTime CreatedUtc);
public sealed record DeliveryLease(Guid Recipient, Guid EventId, long Generation, int Attempts);
public sealed record PreparedDelivery(string Topic, JsonElement Payload, DateTime CreatedUtc)
{
    // Avoid accidentally logging notification content via record interpolation.
    public override string ToString() => "PreparedDelivery { content redacted }";
}
public enum StoreFailure { Denied, Invalid, Conflict, Unavailable, Unexpected }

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
                "57014" or "40001" or "40P01" or "55P03" => StoreFailure.Unavailable,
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
            await using var cmd = Command("SELECT event_id,seq,topic,payload,created_at FROM notify_access.replay($1,$2,$3,$4)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Uuid, recipient), (NpgsqlDbType.Bigint, after), (NpgsqlDbType.Integer, limit));
            await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            var events = new List<NotificationEvent>(limit);
            while (await reader.ReadAsync(ct).ConfigureAwait(false))
            {
                using var json = JsonDocument.Parse(reader.GetString(3), PayloadOptions);
                events.Add(new(reader.GetGuid(0), reader.GetInt64(1), reader.GetString(2), json.RootElement.Clone(), reader.GetDateTime(4)));
            }
            return events;
        }, ct);
    }

    public Task<DeliveryLease?> ClaimAsync(Guid tenant, int seconds, CancellationToken ct = default)
    {
        Require(tenant != Guid.Empty && seconds is >= 5 and <= 300);
        return Execute<DeliveryLease?>(async () =>
        {
            await using var cmd = Command("SELECT recipient,event_id,generation,attempts FROM notify_access.claim($1,$2)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Integer, seconds));
            await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            return await reader.ReadAsync(ct).ConfigureAwait(false)
                ? new DeliveryLease(reader.GetGuid(0), reader.GetGuid(1), reader.GetInt64(2), reader.GetInt32(3)) : null;
        }, ct);
    }

    /// <summary>Delivery-specific claim: missing or disabled consent leaves the event pending.</summary>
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
            await using var cmd = Command("SELECT topic,payload,created_at FROM notify_access.prepare_delivery($1,$2,$3,$4)",
                (NpgsqlDbType.Uuid, tenant), (NpgsqlDbType.Uuid, recipient), (NpgsqlDbType.Uuid, eventId), (NpgsqlDbType.Bigint, generation));
            await using var reader = await cmd.ExecuteReaderAsync(ct).ConfigureAwait(false);
            if (!await reader.ReadAsync(ct).ConfigureAwait(false)) return null;
            using var json = JsonDocument.Parse(reader.GetString(1), PayloadOptions);
            return new PreparedDelivery(reader.GetString(0), json.RootElement.Clone(), reader.GetDateTime(2));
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
