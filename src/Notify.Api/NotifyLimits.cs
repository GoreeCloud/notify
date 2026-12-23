using System.Security.Claims;
using System.Threading.RateLimiting;

namespace GoreeCloud.Notify.Api;

/// <summary>Calls allowed at once after a quiet period, and how many come back each second.</summary>
public sealed record CallRate(int Burst, int PerSecond)
{
    internal bool Valid => Burst is >= 1 and <= 100_000 && PerSecond is >= 1 and <= 10_000;

    /// <summary>One budget per key. A budget that is not full is never forgotten, so waiting out a cleanup does not help.</summary>
    internal static PartitionedRateLimiter<TKey> PerKey<TKey>(Func<TKey, CallRate> rate) where TKey : notnull
        => PartitionedRateLimiter.Create<TKey, TKey>(k => RateLimitPartition.GetTokenBucketLimiter(k, key => new TokenBucketRateLimiterOptions
        {
            TokenLimit = rate(key).Burst, TokensPerPeriod = rate(key).PerSecond, ReplenishmentPeriod = TimeSpan.FromSeconds(1), QueueLimit = 0
        }));
}

/// <summary>Defaults suit a family. They stop a runaway client, not ordinary use.</summary>
public sealed record NotifyLimitOptions
{
    public CallRate Publish { get; init; } = new(60, 2);
    public CallRate Replay { get; init; } = new(60, 2);
    public CallRate ManageConsent { get; init; } = new(30, 1);
    public CallRate DeleteEvents { get; init; } = new(30, 1);
    /// <summary>Higher, because every device confirms every alert.</summary>
    public CallRate UseDevices { get; init; } = new(200, 20);
    public int MaxConcurrent { get; init; } = 64;
    public int MaxConcurrentPerCaller { get; init; } = 16;

    internal CallRate For(StreamOperation operation) => operation switch
    {
        StreamOperation.Publish => Publish, StreamOperation.Replay => Replay, StreamOperation.ManageConsent => ManageConsent,
        StreamOperation.DeleteEvents => DeleteEvents, StreamOperation.UseDevices => UseDevices,
        _ => throw new ArgumentOutOfRangeException(nameof(operation))
    };
}

/// <summary>
/// Limits calls per verified caller and in total, in this process. Every endpoint applies it. Register one
/// instance to change the limits; without one the defaults apply. An open alert stream does not count as a
/// running call, because DeviceHub limits those.
/// </summary>
public sealed class NotifyLimits : IDisposable
{
    internal static readonly NotifyLimits Default = new(new());
    private readonly ConcurrencyLimiter all;
    private readonly PartitionedRateLimiter<string> running;
    private readonly PartitionedRateLimiter<(StreamOperation Operation, string Caller)> rates;

    public NotifyLimits(NotifyLimitOptions options)
    {
        ArgumentNullException.ThrowIfNull(options);
        if (Enum.GetValues<StreamOperation>().Any(o => options.For(o) is not { Valid: true }) ||
            options.MaxConcurrent is < 1 or > 10_000 || options.MaxConcurrentPerCaller < 1 || options.MaxConcurrentPerCaller > options.MaxConcurrent)
            throw new ArgumentException("Notify limits are out of range.", nameof(options));
        all = new(new ConcurrencyLimiterOptions { PermitLimit = options.MaxConcurrent, QueueLimit = 0 });
        running = PartitionedRateLimiter.Create<string, string>(caller => RateLimitPartition.GetConcurrencyLimiter(caller,
            _ => new ConcurrencyLimiterOptions { PermitLimit = options.MaxConcurrentPerCaller, QueueLimit = 0 }));
        rates = CallRate.PerKey<(StreamOperation Operation, string Caller)>(k => options.For(k.Operation));
    }

    internal readonly struct Turn(RateLimitLease? total, RateLimitLease? own, int refused = 0, int retryAfterSeconds = 1) : IDisposable
    {
        /// <summary>0, 429 for this caller's own limits, or 503 when Notify as a whole is full.</summary>
        internal int Refused => refused;
        internal int RetryAfterSeconds => retryAfterSeconds;
        public void Dispose() { own?.Dispose(); total?.Dispose(); }
    }

    internal Turn Enter(ClaimsPrincipal user, StreamOperation operation)
    {
        string caller = user.FindFirst("iss")?.Value + "\n" + user.FindFirst("sub")?.Value;
        // The caller's own limits come first, so that one busy caller is told so and takes no shared place.
        var own = running.AttemptAcquire(caller);
        if (!own.IsAcquired) { own.Dispose(); return new(null, null, 429); }
        var total = all.AttemptAcquire();
        if (!total.IsAcquired) { total.Dispose(); own.Dispose(); return new(null, null, 503); }
        using var rate = rates.AttemptAcquire((operation, caller));
        if (rate.IsAcquired) return new(total, own);
        total.Dispose();
        own.Dispose();
        return new(null, null, 429, RetryAfter(rate));
    }

    internal static int RetryAfter(RateLimitLease lease)
        => lease.TryGetMetadata(MetadataName.RetryAfter, out var wait) ? Math.Max(1, (int)Math.Ceiling(wait.TotalSeconds)) : 1;

    public void Dispose() { all.Dispose(); running.Dispose(); rates.Dispose(); }
}
