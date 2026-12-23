using System.Collections.Frozen;
using System.Security.Claims;
using GoreeCloud.Notify.Postgres;

namespace GoreeCloud.Notify.Api;

/// <summary>Explicit trusted-host grant; never deserialize from a client request.</summary>
public sealed record StreamGrant(string Subject, StreamOperation Operation, Guid Tenant,
    Guid Recipient, AdmittedStorage Storage);

/// <summary>
/// Bounded immutable domain authorization snapshot. Consumes already validated access-token
/// claims; does not validate tokens, discover issuers, provision roles or rotate credentials.
/// Host owns admitted storage lifetimes and must drain requests before disposal/replacement.
/// </summary>
public sealed class IssuerStreamAuthorizer : IStreamAuthorizer
{
    private readonly string issuer;
    private readonly string authenticationType;
    private readonly FrozenDictionary<(string, StreamOperation), StreamBinding> grants;

    public IssuerStreamAuthorizer(string issuer, string authenticationType, IEnumerable<StreamGrant> entries)
    {
        if (!ValidIssuer(issuer) || !ValidText(authenticationType, 128) || entries is null)
            throw Invalid();
        this.issuer = issuer;
        this.authenticationType = authenticationType;
        var map = new Dictionary<(string, StreamOperation), StreamBinding>();
        // Conservative: each grant uses a separate admitted login, including across operations.
        var logins = new HashSet<string>(StringComparer.Ordinal);
        foreach (var grant in entries)
        {
            if (map.Count >= 128 || grant is null || !ValidText(grant.Subject, 256) ||
                !Enum.IsDefined(grant.Operation) || grant.Tenant == Guid.Empty || grant.Recipient == Guid.Empty ||
                grant.Storage is null || grant.Storage.Capability != (grant.Operation == StreamOperation.Publish
                    ? StorageCapability.Publisher : StorageCapability.Recipient) ||
                !logins.Add(grant.Storage.Login) ||
                !map.TryAdd((grant.Subject, grant.Operation), new(grant.Tenant, grant.Recipient, grant.Storage.Store)))
                throw Invalid();
        }
        if (map.Count == 0) throw Invalid();
        grants = map.ToFrozenDictionary();
    }

    internal static ArgumentException Invalid() => new("Invalid Notify stream authorization configuration.");
    private static bool ValidText(string? value, int max) => value is { Length: > 0 } &&
        value.Length <= max && !value.Any(c => char.IsControl(c) || char.IsWhiteSpace(c) || char.IsSurrogate(c));
    private static bool ValidIssuer(string? value) => ValidText(value, 2048) &&
        Uri.TryCreate(value, UriKind.Absolute, out var uri) && uri.Scheme == Uri.UriSchemeHttps &&
        uri.Host.Length > 0 && uri.UserInfo.Length == 0 && uri.Query.Length == 0 && uri.Fragment.Length == 0 &&
        !value!.Contains('\\');

    public ValueTask<StreamBinding?> AuthorizeAsync(ClaimsPrincipal principal, StreamOperation operation,
        CancellationToken cancellationToken)
    {
        cancellationToken.ThrowIfCancellationRequested();
        return ValueTask.FromResult(Enum.IsDefined(operation) && VerifiedSubject(principal, issuer, authenticationType) is { } subject
            ? grants.GetValueOrDefault((subject, operation)) : null);
    }

    /// <summary>The subject of exactly one authenticated identity from the expected issuer, or null.</summary>
    internal static string? VerifiedSubject(ClaimsPrincipal? principal, string issuer, string authenticationType)
    {
        if (principal is null) return null;
        // No fallback to mapped NameIdentifier, email or a second identity.
        using var identities = principal.Identities.GetEnumerator();
        if (!identities.MoveNext()) return null;
        var identity = identities.Current;
        if (identity is null || !identity.IsAuthenticated || identity.AuthenticationType != authenticationType ||
            identities.MoveNext()) return null;
        string? iss = null, sub = null;
        foreach (var claim in identity.Claims)
        {
            if (claim.Type == "iss")
            {
                if (iss is not null) return null;
                iss = claim.Value;
            }
            else if (claim.Type == "sub")
            {
                if (sub is not null) return null;
                sub = claim.Value;
            }
        }
        return string.Equals(iss, issuer, StringComparison.Ordinal) && ValidText(sub, 256) ? sub : null;
    }
}
