using System.Collections.Frozen;
using System.Runtime.CompilerServices;
using System.Security.Claims;
using GoreeCloud.Notify.Postgres;

namespace GoreeCloud.Notify.Api;

/// <summary>
/// The same decisions as IssuerStreamAuthorizer, with grants that can change while Notify runs. It owns
/// the storage of its grants: it closes a removed one once the calls that use it have ended.
/// This changes what this process hands out. The database grant stays authoritative, so revoke there first.
/// </summary>
public sealed class LiveStreamAuthorizer : IStreamAuthorizer, IAsyncDisposable
{
    private readonly string issuer, authenticationType;
    private readonly TimeSpan drain;
    private readonly Lock gate = new();
    private readonly ConditionalWeakTable<AdmittedStorage, Entry> known = [];
    private volatile FrozenDictionary<(string, StreamOperation), Entry> current = FrozenDictionary<(string, StreamOperation), Entry>.Empty;
    private bool closed;

    /// <param name="issuer">The exact HTTPS issuer.</param>
    /// <param name="authenticationType">The authentication type of the token check.</param>
    /// <param name="grants">At least one. Rejected as a whole if any is invalid, and then nothing is owned.</param>
    /// <param name="drain">How long calls on a removed grant may still take. 30 seconds by default.</param>
    public LiveStreamAuthorizer(string issuer, string authenticationType, IEnumerable<StreamGrant> grants, TimeSpan? drain = null)
    {
        (this.issuer, this.authenticationType, this.drain) = (issuer, authenticationType, drain ?? TimeSpan.FromSeconds(30));
        if (this.drain <= TimeSpan.Zero || this.drain > TimeSpan.FromMinutes(5)) throw new ArgumentOutOfRangeException(nameof(drain));
        current = Build(grants);
    }

    /// <summary>
    /// Replaces all grants at once. New calls use the new list immediately. An unchanged grant with the same
    /// storage carries on undisturbed. A removed or changed one ends its open alert streams at once, lets running
    /// calls finish, and then closes its storage; the task completes after that. An invalid list changes nothing.
    /// </summary>
    public Task ReplaceAsync(IEnumerable<StreamGrant> grants)
    {
        Entry[] removed;
        lock (gate)
        {
            ObjectDisposedException.ThrowIf(closed, this);
            var next = Build(grants);
            removed = current.Values.Except(next.Values).ToArray();
            current = next;
        }
        return Task.WhenAll(removed.Select(e => e.EndAsync(drain)));
    }

    public ValueTask<StreamBinding?> AuthorizeAsync(ClaimsPrincipal principal, StreamOperation operation, CancellationToken cancellationToken)
    {
        cancellationToken.ThrowIfCancellationRequested();
        if (!Enum.IsDefined(operation) || IssuerStreamAuthorizer.VerifiedSubject(principal, issuer, authenticationType) is not { } subject)
            return ValueTask.FromResult<StreamBinding?>(null);
        // An entry ends only after the new list is in place, so a second look finds the current answer.
        while (current.TryGetValue((subject, operation), out var entry))
            if (entry.Enter() is { } binding) return ValueTask.FromResult<StreamBinding?>(binding);
        return ValueTask.FromResult<StreamBinding?>(null);
    }

    private FrozenDictionary<(string, StreamOperation), Entry> Build(IEnumerable<StreamGrant> grants)
    {
        var list = grants?.ToArray() ?? [];
        _ = new IssuerStreamAuthorizer(issuer, authenticationType, list); // Applies every rule for a list.
        var next = new Dictionary<(string, StreamOperation), Entry>();
        foreach (var grant in list)
        {
            // Storage never moves to another person or purpose, and closed storage never returns.
            if (known.TryGetValue(grant.Storage, out var entry) && (entry.Grant != grant || !current.Values.Contains(entry)))
                throw IssuerStreamAuthorizer.Invalid();
            next.Add((grant.Subject, grant.Operation), entry ?? new Entry(grant));
        }
        foreach (var entry in next.Values) known.TryAdd(entry.Grant.Storage, entry);
        return next.ToFrozenDictionary();
    }

    public async ValueTask DisposeAsync()
    {
        Entry[] removed;
        lock (gate)
        {
            if (closed) return;
            closed = true;
            removed = [.. current.Values];
            current = FrozenDictionary<(string, StreamOperation), Entry>.Empty;
        }
        await Task.WhenAll(removed.Select(e => e.EndAsync(drain))).ConfigureAwait(false);
    }

    private sealed class Entry(StreamGrant grant)
    {
        private readonly Lock gate = new();
        private readonly CancellationTokenSource end = new();
        private readonly TaskCompletionSource idle = new(TaskCreationOptions.RunContinuationsAsynchronously);
        private int users;
        private bool ended;
        internal StreamGrant Grant => grant;

        internal StreamBinding? Enter()
        {
            lock (gate)
            {
                if (ended) return null;
                users++;
            }
            return new StreamBinding(grant.Tenant, grant.Recipient, grant.Storage.Store) { Lease = new Use(this), Ended = end.Token };
        }

        private void Leave()
        {
            lock (gate) if (--users == 0 && ended) idle.TrySetResult();
        }

        internal async Task EndAsync(TimeSpan drain)
        {
            lock (gate)
            {
                ended = true;
                if (users == 0) idle.TrySetResult();
            }
            await end.CancelAsync().ConfigureAwait(false);
            try { await idle.Task.WaitAsync(drain).ConfigureAwait(false); }
            catch (TimeoutException) { } // Close it anyway. A call that is still running then fails.
            await grant.Storage.DisposeAsync().ConfigureAwait(false);
        }

        private sealed class Use(Entry entry) : IDisposable
        {
            private int left;
            public void Dispose() { if (Interlocked.Exchange(ref left, 1) == 0) entry.Leave(); }
        }
    }
}
