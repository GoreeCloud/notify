using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;

namespace GoreeCloud.Notify.Api;

/// <summary>Tells an app where people sign in, so that they only have to type one address.</summary>
public static class SignInMetadata
{
    /// <summary>
    /// Publishes OAuth 2.0 Protected Resource Metadata (RFC 9728) for this server. Open to everyone and
    /// holds nothing personal. The host supplies both addresses; neither comes from a request.
    /// </summary>
    /// <param name="resource">The address that people type into the app, without a trailing slash.</param>
    /// <param name="issuer">The one Identity issuer that the host also gives to its token check.</param>
    public static IEndpointConventionBuilder MapNotifySignInMetadata(this IEndpointRouteBuilder endpoints, string resource, string issuer)
    {
        if (!Usable(resource, out var address)) throw new ArgumentException("An https address without a query is required.", nameof(resource));
        if (!Usable(issuer, out _)) throw new ArgumentException("An https issuer without a query is required.", nameof(issuer));
        var answer = new
        {
            resource,
            authorization_servers = new[] { issuer },
            scopes_supported = Enum.GetValues<StreamOperation>().Select(o => NotifyPermissions.Required(o).Scope).Order(StringComparer.Ordinal).ToArray(),
            bearer_methods_supported = new[] { "header" },
            resource_name = "GoreeCloud Notify"
        };
        // The part of the address after the host follows the well-known name (RFC 9728, section 3.1).
        return endpoints.MapGet("/.well-known/oauth-protected-resource" + address!.AbsolutePath.TrimEnd('/'), (HttpContext context) =>
        {
            context.Response.Headers.CacheControl = "no-store";
            return Results.Json(answer);
        }).AllowAnonymous();
    }

    /// <summary>Whether an address can be published here. For hosts that check their settings first.</summary>
    public static bool IsUsable(string? value) => Usable(value, out _);

    private static bool Usable(string? value, out Uri? uri) => Uri.TryCreate(value, UriKind.Absolute, out uri) && uri.Scheme == Uri.UriSchemeHttps &&
        uri.UserInfo.Length == 0 && uri.Query.Length == 0 && uri.Fragment.Length == 0 && !value!.EndsWith('/') && !value.Any(char.IsWhiteSpace);
}
