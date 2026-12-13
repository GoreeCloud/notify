using System.Text.Json;
using GoreeCloud.Notify.Postgres;
using Npgsql;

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
await Reject(() => denied.ClaimAsync(tenant, 30), StoreFailure.Denied, "worker no grant");
await Reject(() => worker.ClaimAsync(other, 30), StoreFailure.Denied, "worker wrong tenant");
await Reject(() => worker.ClaimAsync(tenant, 1), StoreFailure.Invalid, "lease bound");
var lease = await worker.ClaimAsync(tenant, 30) ?? throw new Exception("missing lease");
Check(lease.EventId == first.EventId && lease.Recipient == recipient && lease.Generation == 1, "lease claim");
Check(await otherWorker.ClaimAsync(tenant, 30) is null, "competing lease denied");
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
Console.WriteLine($"ADAPTER_FIXTURE_PASSED {count} checks");
