using System.Net.Http.Headers;
using System.Security.Claims;
using System.Text.Encodings.Web;
using GoreeCloud.Notify.Api;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;

namespace GoreeCloud.Notify.Identity;

public static class AccessTokenAuthentication
{
    /// <summary>Pass this to IssuerStreamAuthorizer as the expected authentication type.</summary>
    public const string Scheme = "GoreeCloud.Identity";

    /// <summary>Registers the sign-in check and the policy that every Notify endpoint requires.
    /// The host keeps ownership of the verifier and disposes it after it stops.</summary>
    public static IServiceCollection AddNotifyIdentity(this IServiceCollection services, AccessTokenVerifier verifier)
    {
        ArgumentNullException.ThrowIfNull(verifier);
        services.AddSingleton(new VerifierHandle(verifier));
        // This request log writes full addresses. A client that wrongly puts its token there would leave it in the log.
        services.AddLogging(l => l.AddFilter("Microsoft.AspNetCore.Hosting.Diagnostics", LogLevel.Warning));
        services.AddAuthentication(Scheme).AddScheme<AuthenticationSchemeOptions, AccessTokenHandler>(Scheme, null);
        services.AddAuthorization(o => o.AddPolicy(NotifyEndpoints.Policy, p => p.AddAuthenticationSchemes(Scheme).RequireAuthenticatedUser()));
        return services;
    }
}

// Keeps the container from disposing a verifier that the host owns.
internal sealed record VerifierHandle(AccessTokenVerifier Verifier);

internal sealed class AccessTokenHandler(IOptionsMonitor<AuthenticationSchemeOptions> options, ILoggerFactory logger, UrlEncoder encoder,
    VerifierHandle handle) : AuthenticationHandler<AuthenticationSchemeOptions>(options, logger, encoder)
{
    // Its own name, so that a host can keep these lines and drop the three that ASP.NET Core adds to each of them.
    private readonly ILogger log = logger.CreateLogger("GoreeCloud.Notify.Identity.SignIn");
    private AccessFailure? failure;

    protected override async Task<AuthenticateResult> HandleAuthenticateAsync()
    {
        // Only the header. A token in an address or form ends up in logs and history.
        var header = Request.Headers.Authorization;
        if (header.Count == 0) return AuthenticateResult.NoResult();
        if (header.Count != 1 || !AuthenticationHeaderValue.TryParse(header[0], out var value) ||
            !string.Equals(value.Scheme, "Bearer", StringComparison.OrdinalIgnoreCase)) return Refuse(AccessFailure.InvalidToken);
        AccessPrincipal caller;
        try { caller = await handle.Verifier.VerifyAsync(value.Parameter, null, Context.RequestAborted); }
        catch (AccessTokenException e)
        {
            log.LogInformation("Access token refused: {Reason}", e.Reason);
            return Refuse(e.Failure);
        }
        var identity = new ClaimsIdentity([new("iss", caller.Issuer), new("sub", caller.Subject), new("client_id", caller.ClientId),
            new(NotifyPermissions.ScopeClaim, string.Join(' ', caller.Scopes)),
            new(NotifyPermissions.CallerClaim, caller.Caller == CallerType.Person ? NotifyPermissions.Person : NotifyPermissions.Service)], Scheme.Name);
        // Lets the alert stream end when the token does.
        return AuthenticateResult.Success(new(new ClaimsPrincipal(identity), new AuthenticationProperties { ExpiresUtc = caller.ExpiresUtc }, Scheme.Name));
    }

    private AuthenticateResult Refuse(AccessFailure why) { failure = why; return AuthenticateResult.Fail("Access token refused."); }

    protected override Task HandleChallengeAsync(AuthenticationProperties properties)
    {
        Response.Headers.CacheControl = "no-store";
        // An outage at Identity is not the caller's fault, and signing in again would not help.
        if (failure == AccessFailure.Unavailable)
        {
            Response.Headers.RetryAfter = "5";
            Response.StatusCode = StatusCodes.Status503ServiceUnavailable;
            return Response.WriteAsJsonAsync(new { error = "unavailable" });
        }
        if (failure == AccessFailure.RateLimited)
        {
            Response.Headers.RetryAfter = "1";
            Response.StatusCode = StatusCodes.Status429TooManyRequests;
            return Response.WriteAsJsonAsync(new { error = "rate_limited" });
        }
        Response.Headers.WWWAuthenticate = failure is null ? "Bearer" : "Bearer error=\"invalid_token\"";
        Response.StatusCode = StatusCodes.Status401Unauthorized;
        return Response.WriteAsJsonAsync(new { error = "unauthorized" });
    }
}
