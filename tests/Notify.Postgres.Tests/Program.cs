using System.Text.Json;
using GoreeCloud.Notify.Postgres;
using Npgsql;

if (args is ["--identity"]) { await IdentityFixture.RunAsync(); return; }
if (args is ["--engine-check"]) { await EngineCheck.RunAsync(); return; }
if (args is ["--identity-api"]) { await IdentityApiFixture.RunAsync(); return; }
if (args is ["--operations"]) { await OperationsFixture.RunAsync(); return; }
if (args is ["--http-api"]) { await HttpFixture.RunAsync(); return; }
if (args is ["--serve", var configFile]) { await ServeFixture.RunAsync(configFile); return; }
if (args is ["--device-http"]) { await DeviceHttpFixture.RunAsync(); return; }
if (args is ["--connected-delivery"]) { await ConnectedFixture.RunAsync(); return; }
if (args is ["--delivery-consent"]) { await DeliveryFixture.RunAsync(); return; }
if (args is ["--secure-connection"]) { await ConnectionFixture.RunAsync(); return; }

const string TenantText = "00000000-0000-0000-0000-000000000100";
var tenant = Guid.Parse(TenantText);
var recipient = Guid.Parse("00000000-0000-0000-0000-000000000101");
var other = Guid.Parse("00000000-0000-0000-0000-000000000199");
const string topic = "alerts/security";
// Test-only: network-none namespace, disposable local database; no credentials or production host.
NpgsqlDataSource Source(string role) => NpgsqlDataSource.Create(new NpgsqlConnectionStringBuilder
{
    Host = "127.0.0.1", Port = 5432, Database = "notify_fixture", Username = role,
    SslMode = SslMode.Disable, Timeout = 3, CommandTimeout = 10, Pooling = true,
    IncludeErrorDetail = false, ApplicationName = "notify-adapter-fixture"
}.ConnectionString);
await using var pubSource = Source("fixture_publisher");
await using var readerSource = Source("fixture_reader");
await using var workerSource = Source("fixture_worker_a");
await using var otherWorkerSource = Source("fixture_worker_b");
await using var deniedSource = Source("fixture_nogrant");
var publisher = new ScopedStore(pubSource);
var reader = new ScopedStore(readerSource);
var worker = new ScopedStore(workerSource);
var otherWorker = new ScopedStore(otherWorkerSource);
var denied = new ScopedStore(deniedSource);
using var body = JsonDocument.Parse("""{"body":"synthetic ' ; SELECT --","nested":{"number":1}}""");
using var changed = JsonDocument.Parse("""{"body":"different"}""");
int count = 0;
void Check(bool value, string label)
{
    if (!value) throw new Exception("FAIL " + label);
    Console.WriteLine("PASS " + label); count++;
}
async Task Reject(Func<Task> action, StoreFailure expected, string label)
{
    try { await action(); }
    catch (StoreException e)
    {
        Check(e.Failure == expected && e.InnerException is null, label);
        return;
    }
    throw new Exception("FAIL expected rejection " + label);
}

const string key = "key'; SELECT 1; --";
var first = await publisher.PublishAsync(tenant, recipient, key, topic, body.RootElement);
Check(first.Created && first.Sequence == 1, "publish via typed parameters");
var duplicate = await publisher.PublishAsync(tenant, recipient, key, topic, body.RootElement);
Check(!duplicate.Created && duplicate.EventId == first.EventId, "idempotent duplicate");
await Reject(() => publisher.PublishAsync(tenant, recipient, key, topic, changed.RootElement), StoreFailure.Conflict, "duplicate conflict");
await Reject(() => publisher.PublishAsync(tenant, other, key, topic, body.RootElement), StoreFailure.Denied, "publisher wrong recipient");
await Reject(() => publisher.PublishAsync(other, recipient, key, topic, body.RootElement), StoreFailure.Denied, "publisher wrong tenant");
await Reject(() => publisher.PublishAsync(tenant, recipient, "other", "alerts/security/child", body.RootElement), StoreFailure.Denied, "exact topic restriction");
await Reject(() => denied.PublishAsync(tenant, recipient, key, topic, body.RootElement), StoreFailure.Denied, "no grant");
await Reject(() => publisher.PublishAsync(tenant, recipient, "", topic, body.RootElement), StoreFailure.Invalid, "empty key");
await Reject(() => publisher.PublishAsync(tenant, recipient, new string('é',65), topic, body.RootElement), StoreFailure.Invalid, "UTF8 key limit");
await Reject(() => publisher.PublishAsync(tenant, recipient, "x\0y", topic, body.RootElement), StoreFailure.Invalid, "NUL key");
await Reject(() => publisher.PublishAsync(tenant, recipient, key, "a//b", body.RootElement), StoreFailure.Invalid, "invalid topic");
using var oversized = JsonDocument.Parse("{\"body\":\"" + new string('x', 16385) + "\"}");
await Reject(() => publisher.PublishAsync(tenant, recipient, key, topic, oversized.RootElement), StoreFailure.Invalid, "oversized payload");
using var scalar = JsonDocument.Parse("1");
await Reject(() => publisher.PublishAsync(tenant, recipient, key, topic, scalar.RootElement), StoreFailure.Invalid, "scalar payload");
await Reject(() => publisher.ReplayAsync(tenant, recipient, 0, 10), StoreFailure.Denied, "publisher cannot read");
await Reject(() => reader.PublishAsync(tenant, recipient, key, topic, body.RootElement), StoreFailure.Denied, "reader cannot publish");
await Reject(() => reader.ReplayAsync(other, recipient, 0, 10), StoreFailure.Denied, "reader wrong tenant");
await Reject(() => reader.ReplayAsync(tenant, other, 0, 10), StoreFailure.Denied, "reader wrong recipient");
await Reject(() => reader.ReplayAsync(tenant, recipient, -1, 10), StoreFailure.Invalid, "negative cursor");
await Reject(() => reader.ReplayAsync(tenant, recipient, 0, 101), StoreFailure.Invalid, "page bound");
var events = await reader.ReplayAsync(tenant, recipient, 0, 1);
Check(events.Count == 1 && events[0].EventId == first.EventId && events[0].Sequence == 1 &&
    events[0].Payload.GetProperty("body").GetString() == body.RootElement.GetProperty("body").GetString() &&
    events[0].CreatedUtc.Kind == DateTimeKind.Utc, "scoped replay and JSON lifetime");
Check((await reader.ReplayAsync(tenant, recipient, 1, 1)).Count == 0, "cursor exclusive");
await Reject(() => denied.ClaimDeliveryAsync(tenant, 30), StoreFailure.Denied, "worker no grant");
await Reject(() => worker.ClaimDeliveryAsync(other, 30), StoreFailure.Denied, "worker wrong tenant");
await Reject(() => worker.ClaimDeliveryAsync(tenant, 1), StoreFailure.Invalid, "lease bound");
var lease = await worker.ClaimDeliveryAsync(tenant, 30) ?? throw new Exception("missing lease");
Check(lease.EventId == first.EventId && lease.Recipient == recipient && lease.Generation == 1, "lease claim");
Check(await otherWorker.ClaimDeliveryAsync(tenant, 30) is null, "competing lease denied");
Check(!await otherWorker.FinishAsync(tenant, recipient, lease.EventId, lease.Generation, true, 0), "different worker cannot finish");
Check(!await worker.FinishAsync(tenant, recipient, lease.EventId, lease.Generation + 1, true, 0), "wrong generation denied");
Check(await worker.FinishAsync(tenant, recipient, lease.EventId, lease.Generation, true, 0), "owned lease completion");
Check(!await worker.FinishAsync(tenant, recipient, lease.EventId, lease.Generation, true, 0), "duplicate completion denied");
Check(await worker.ReapAsync(tenant, 10) == 0, "bounded reap");
using var cancelled = new CancellationTokenSource();
cancelled.Cancel();
try { await reader.ReplayAsync(tenant, recipient, 0, 1, cancelled.Token); throw new Exception("FAIL cancellation"); }
catch (OperationCanceledException) { Check(true, "pre-cancelled operation"); }
// Fixture owner is used ONLY to simulate operator revocation and a blocked command.
await using var owner = Source("postgres");
async Task Admin(string sql)
{
    await using var cmd = owner.CreateCommand(sql);
    await cmd.ExecuteNonQueryAsync();
}
await Admin("UPDATE notify_access.publish_grant SET consent=false WHERE role_name='fixture_publisher'");
await Reject(() => publisher.PublishAsync(tenant, recipient, key, topic, body.RootElement), StoreFailure.Denied, "pooled publisher consent revoked");
await Admin("UPDATE notify_access.publish_grant SET consent=true WHERE role_name='fixture_publisher'");
await Admin("UPDATE notify_access.read_grant SET active=false WHERE role_name='fixture_reader'");
await Reject(() => reader.ReplayAsync(tenant, recipient, 0, 1), StoreFailure.Denied, "pooled reader revoked");
await Admin("UPDATE notify_access.read_grant SET active=true WHERE role_name='fixture_reader'");
using var invalidJson = JsonDocument.Parse("""{"body":"\u0000"}""");
await Reject(() => publisher.PublishAsync(tenant, recipient, "json-null", topic, invalidJson.RootElement), StoreFailure.Invalid, "PostgreSQL JSONB invalid unicode sanitized");
await using (var hold = await owner.OpenConnectionAsync())
await using (var transaction = await hold.BeginTransactionAsync())
{
    await using var lockCmd = new NpgsqlCommand("SELECT 1 FROM notify_access.publish_grant WHERE role_name='fixture_publisher' FOR UPDATE", hold, transaction);
    await lockCmd.ExecuteScalarAsync();
    using var token = new CancellationTokenSource(TimeSpan.FromSeconds(8));
    var pending = publisher.PublishAsync(tenant, recipient, "cancelled-during-lock", topic, body.RootElement, token.Token);
    bool blocked = false;
    for (int i = 0; i < 40; i++)
    {
        await using var status = owner.CreateCommand("SELECT count(*) FROM pg_stat_activity WHERE usename='fixture_publisher' AND cardinality(pg_blocking_pids(pid))>0");
        if ((long)(await status.ExecuteScalarAsync() ?? 0L) > 0) { blocked = true; break; }
        await Task.Delay(50);
    }
    Check(blocked, "observed blocked database operation");
    token.Cancel();
    try { await pending; throw new Exception("FAIL in-flight cancellation"); }
    catch (OperationCanceledException) { Check(true, "in-flight query cancellation"); }
    await transaction.RollbackAsync();
}
Check((await reader.ReplayAsync(tenant, recipient, 0, 100)).Count == 1, "cancelled write not committed");
var afterCancel = await publisher.PublishAsync(tenant, recipient, "after-cancel", topic, body.RootElement);
Check(afterCancel.Sequence == 2 && afterCancel.Created, "pooled connection reusable after cancellation");
// Regression probes: each runs independently so the baseline exposes all defects.
int defects = 0;
async Task Regression(Func<Task> action, string label)
{
    try { await action(); Check(true, label); }
    catch (Exception e) { Console.WriteLine("REGRESSION FAIL " + label + ": " + e.GetType().Name); defects++; }
}
await Regression(async () =>
{
    using var ambiguous = JsonDocument.Parse("""{"nested":{"name":1,"\u006eame":2}}""");
    await Reject(() => publisher.PublishAsync(tenant, recipient, "ambiguous", topic, ambiguous.RootElement), StoreFailure.Invalid, "duplicate decoded JSON property");
}, "ambiguous JSON rejected");
await Regression(async () =>
{
    using var deep = JsonDocument.Parse("{\"value\":" + new string('[', 65) + "0" + new string(']', 65) + "}", new JsonDocumentOptions { MaxDepth = 128 });
    await Reject(() => publisher.PublishAsync(tenant, recipient, "deep", topic, deep.RootElement), StoreFailure.Invalid, "deep JSON");
}, "deep JSON rejected");
await Regression(async () =>
{
    // Separate tenant scope; owner fixture simulates an exhausted leased job.
    var rt = Guid.Parse("00000000-0000-0000-0000-000000000777");
    await Admin("INSERT INTO notify_access.worker_grant(role_oid,role_name,tenant,active) SELECT oid,rolname,'00000000-0000-0000-0000-000000000777',true FROM pg_roles WHERE rolname='fixture_worker_a'");
    await Admin("SELECT * FROM notify.publish('00000000-0000-0000-0000-000000000777','00000000-0000-0000-0000-000000000101','00000000-0000-0000-0000-000000000102','reap-test','alerts/security','{}')");
    var expired = await worker.ClaimDeliveryAsync(rt, 30) ?? throw new Exception("missing lease");
    await Admin("UPDATE notify.outbox SET attempts=5,lease_until=clock_timestamp()-interval '1 second' WHERE tenant='00000000-0000-0000-0000-000000000777'");
    Check(await worker.ReapAsync(rt, 1) == 1, "reap exhausted owned lease");
    await using var query = owner.CreateCommand("SELECT state='dead' AND lease_actor IS NULL AND lease_actor_name IS NULL FROM notify.outbox WHERE tenant='00000000-0000-0000-0000-000000000777'");
    if (await query.ExecuteScalarAsync() is not true) throw new Exception("stale ownership");
}, "dead lease ownership cleared");
await Regression(async () =>
{
    var rt = Guid.Parse("00000000-0000-0000-0000-000000000777");
    await Admin("SELECT * FROM notify.publish('00000000-0000-0000-0000-000000000777','00000000-0000-0000-0000-000000000101','00000000-0000-0000-0000-000000000102','held-test','alerts/held','{}')");
    Check(await worker.ExpireHeldAsync(rt, TimeSpan.FromHours(1), 10) == 0, "recent held event kept");
    await Admin("UPDATE notify.event SET created_at=clock_timestamp()-interval '2 days' WHERE idempotency_key='held-test'");
    await Admin("UPDATE notify.outbox SET due_at=clock_timestamp()-interval '2 days' WHERE tenant='00000000-0000-0000-0000-000000000777' AND state='pending'");
    Check(await worker.ExpireHeldAsync(rt, TimeSpan.FromDays(3), 10) == 0, "minimum age respected");
    Check(await worker.ExpireHeldAsync(rt, TimeSpan.FromDays(1), 10) == 1, "old held event expired");
    Check(await worker.ExpireHeldAsync(rt, TimeSpan.FromDays(1), 10) == 0, "expiry not repeated");
    await Reject(() => publisher.ExpireHeldAsync(rt, TimeSpan.FromDays(1), 10), StoreFailure.Denied, "publisher cannot expire");
    await Reject(() => worker.ExpireHeldAsync(other, TimeSpan.FromDays(1), 10), StoreFailure.Denied, "expiry wrong tenant");
    await Reject(() => worker.ExpireHeldAsync(rt, TimeSpan.FromMinutes(59), 10), StoreFailure.Invalid, "expiry minimum age bound");
    await Reject(() => worker.ExpireHeldAsync(rt, TimeSpan.MaxValue, 10), StoreFailure.Invalid, "expiry maximum age bound");
    await Reject(() => worker.ExpireHeldAsync(rt, TimeSpan.FromDays(1), 1001), StoreFailure.Invalid, "expiry batch bound");
}, "held event expiry");
await Regression(async () =>
{
    var rt = Guid.Parse("00000000-0000-0000-0000-000000000777");
    await Reject(() => worker.CountDueRecordsAsync(rt), StoreFailure.Denied, "ordinary worker cannot count for cleanup");
    await Reject(() => worker.RemoveDueRecordsAsync(rt, 10), StoreFailure.Denied, "ordinary worker cannot clean up");
    await Admin("UPDATE notify_access.worker_grant SET purge=true WHERE role_name='fixture_worker_a' AND tenant='00000000-0000-0000-0000-000000000777'");
    Check(await worker.CountDueRecordsAsync(rt) == new CleanupCounts(0, 0, 0, 0, 0), "fresh records are not due");
    await Admin("UPDATE notify.outbox SET finished_at=clock_timestamp()-interval '91 days' WHERE tenant='00000000-0000-0000-0000-000000000777' AND finished_at IS NOT NULL");
    Check(await worker.CountDueRecordsAsync(rt) == new CleanupCounts(0, 1, 1, 0, 0), "count-only mode reports due records");
    Check(await worker.CountDueRecordsAsync(rt) == new CleanupCounts(0, 1, 1, 0, 0), "count-only mode removes nothing");
    Check(await worker.RemoveDueRecordsAsync(rt, 10) == new CleanupCounts(0, 1, 1, 0, 0), "due records removed");
    Check(await worker.RemoveDueRecordsAsync(rt, 10) == new CleanupCounts(0, 0, 0, 0, 0), "cleanup finishes");
    await Reject(() => worker.RemoveDueRecordsAsync(rt, 0), StoreFailure.Invalid, "cleanup batch bound");
    await Reject(() => publisher.RemoveDueRecordsAsync(rt, 10), StoreFailure.Denied, "publisher cannot clean up");
}, "retention cleanup");
// Verify exact boundary and database enforcement even if a caller bypasses the adapter.
using var boundary = JsonDocument.Parse("{\"value\":" + new string('[',31) + "0" + new string(']',31) + "}");
var bounded = await publisher.PublishAsync(tenant, recipient, "depth-boundary", topic, boundary.RootElement);
Check(bounded.Sequence == 3 && bounded.Created, "depth 32 accepted with no sequence gaps");
Check((await reader.ReplayAsync(tenant, recipient, 2, 1))[0].EventId == bounded.EventId, "depth boundary replayable");
await Regression(async () =>
{
    using var tooDeep = JsonDocument.Parse("{\"value\":" + new string('[',32) + "0" + new string(']',32) + "}");
    await Reject(() => publisher.PublishAsync(tenant, recipient, "depth-33", topic, tooDeep.RootElement), StoreFailure.Invalid, "depth 33 rejected");
    await using var raw = pubSource.CreateCommand("SELECT * FROM notify_access.publish($1,$2,$3,$4,$5)");
    raw.Parameters.Add(new NpgsqlParameter { NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Uuid, Value = tenant });
    raw.Parameters.Add(new NpgsqlParameter { NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Uuid, Value = recipient });
    raw.Parameters.Add(new NpgsqlParameter { NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Text, Value = "direct-deep" });
    raw.Parameters.Add(new NpgsqlParameter { NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Text, Value = topic });
    raw.Parameters.Add(new NpgsqlParameter { NpgsqlDbType = NpgsqlTypes.NpgsqlDbType.Jsonb, Value = tooDeep.RootElement.GetRawText() });
    try { await raw.ExecuteNonQueryAsync(); throw new Exception("direct depth bypass"); }
    catch (PostgresException ex) when (ex.SqlState == "23514") { Check(true, "database depth constraint"); }
}, "direct database cannot bypass depth limit");
Check((await reader.ReplayAsync(tenant, recipient, 0, 100)).Count == 3, "rejected payloads did not persist");
var disposable = JsonDocument.Parse("{}");
var disposedPayload = disposable.RootElement;
disposable.Dispose();
await Reject(() => publisher.PublishAsync(tenant, recipient, "disposed", topic, disposedPayload), StoreFailure.Invalid, "disposed payload sanitized");
if (defects > 0) throw new Exception($"REGRESSION_FAILURES={defects}");
Console.WriteLine($"ADAPTER_FIXTURE_PASSED {count} checks");
