using System.Security.Claims;

namespace GoreeCloud.Notify.Api;

/// <summary>
/// The founder-approved permission for each operation, and who may use it. A permission only allows
/// asking: the stream authorizer and the database still decide about the stream itself.
/// </summary>
public static class NotifyPermissions
{
    public const string ScopeClaim = "scope", CallerClaim = "notify_caller", Person = "person", Service = "service";

    public static (string Scope, string Caller) Required(StreamOperation operation) => operation switch
    {
        StreamOperation.Publish => ("notify.events.publish", Service),
        StreamOperation.Replay => ("notify.inbox.read", Person),
        StreamOperation.DeleteEvents => ("notify.inbox.delete", Person),
        StreamOperation.ManageConsent => ("notify.consents.manage", Person),
        StreamOperation.UseDevices => ("notify.devices.use", Person),
        _ => throw new ArgumentOutOfRangeException(nameof(operation))
    };

    /// <summary>True only for one identity with exactly one scope claim and one caller claim that both match.</summary>
    internal static bool Allows(ClaimsPrincipal user, StreamOperation operation)
    {
        var (scope, caller) = Required(operation);
        if (user.Identities.Count() != 1) return false;
        var scopes = user.FindAll(ScopeClaim).ToArray();
        var callers = user.FindAll(CallerClaim).ToArray();
        return scopes.Length == 1 && callers.Length == 1 && callers[0].Value == caller &&
            scopes[0].Value.Split(' ').Contains(scope, StringComparer.Ordinal);
    }
}
