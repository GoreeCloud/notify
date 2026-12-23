using System.Net;
using System.Security.Cryptography;
using System.Text.Json;
using GoreeCloud.Notify.Api;
using GoreeCloud.Notify.Delivery;
using GoreeCloud.Notify.Postgres;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;

// The real API, worker and database for client tests, until the process is stopped. Synthetic
// people with random tokens, plain HTTP, reachable only through a loopback port of the test
// computer. Never a template for a real host.
internal static class ServeFixture
{
    public static async Task RunAsync(string tokenFile)
    {
        var tenant = Guid.Parse("00000000-0000-0000-0000-000000000750");
        var owner = Guid.Parse("00000000-0000-0000-0000-000000000751");
        string password = File.ReadAllText("/fixture-tls/password");
        Task<AdmittedStorage> Open(string login, StorageCapability capability) => SecureConnection.OpenAdmittedAsync(
            "localhost", 5432, "notify_fixture", login, password, "/fixture-tls/ca.crt", capability, 4);
        await using var publish = await Open("fixture_secure_publisher", StorageCapability.Publisher);
        await using var devices = await Open("fixture_secure_device", StorageCapability.Recipient);
        await using var inbox = await Open("fixture_secure_inbox", StorageCapability.Recipient);
        await using var consent = await Open("fixture_secure_chooser", StorageCapability.Recipient);
        await using var work = await Open("fixture_secure_worker", StorageCapability.Worker);
        var tokens = new[] { "publisher", "owner" }.ToDictionary(n => n, _ => Convert.ToHexString(RandomNumberGenerator.GetBytes(32)));
        var hub = new DeviceHub();
        var builder = WebApplication.CreateSlimBuilder();
        builder.Logging.ClearProviders();
        builder.WebHost.ConfigureKestrel(k => { k.Listen(IPAddress.Any, 8080); k.AddServerHeader = false; });
        builder.Services.AddSingleton(new FixtureTokens(tokens.ToDictionary(t => t.Value, t => t.Key)));
        builder.Services.AddSingleton(hub);
        builder.Services.AddSingleton<IStreamAuthorizer>(new IssuerStreamAuthorizer(HttpFixture.Issuer, HttpFixture.Scheme,
        [
            new("publisher", StreamOperation.Publish, tenant, owner, publish),
            new("owner", StreamOperation.UseDevices, tenant, owner, devices),
            new("owner", StreamOperation.Replay, tenant, owner, inbox),
            new("owner", StreamOperation.ManageConsent, tenant, owner, consent)
        ]));
        builder.Services.AddAuthentication(HttpFixture.Scheme).AddScheme<AuthenticationSchemeOptions, FixtureAuth>(HttpFixture.Scheme, _ => { });
        builder.Services.AddAuthorization(o => o.AddPolicy(NotifyEndpoints.Policy,
            p => p.AddAuthenticationSchemes(HttpFixture.Scheme).RequireAuthenticatedUser()));
        await using var app = builder.Build();
        app.UseAuthentication();
        app.UseAuthorization();
        app.MapNotifyV1();
        app.MapNotifyDevicesV1();
        await app.StartAsync();
        using var stop = CancellationTokenSource.CreateLinkedTokenSource(app.Lifetime.ApplicationStopping);
        var worker = new DeliveryWorker(new AdmittedDeliveryStore(work), hub, tenant).RunAsync(stop.Token);
        await File.WriteAllTextAsync(tokenFile, JsonSerializer.Serialize(tokens));
        Console.WriteLine("SERVING");
        await Task.WhenAny(worker, app.WaitForShutdownAsync());
        await stop.CancelAsync();
        await worker;
    }
}
