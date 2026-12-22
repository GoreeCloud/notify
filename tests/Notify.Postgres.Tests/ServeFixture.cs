using System.Net;
using System.Security.Cryptography.X509Certificates;
using System.Text.Json;
using GoreeCloud.Notify.Api;
using GoreeCloud.Notify.Delivery;
using GoreeCloud.Notify.Identity;
using GoreeCloud.Notify.Postgres;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;

// The real API, sign-in check, worker and database for client tests, until the process is stopped.
// Identity is a throwaway engine that tests/android/serve.sh starts. Never a template for a real host.
internal static class ServeFixture
{
    public static async Task RunAsync(string configFile)
    {
        var tenant = Guid.Parse("00000000-0000-0000-0000-000000000750");
        var owner = Guid.Parse("00000000-0000-0000-0000-000000000751");
        using var config = JsonDocument.Parse(await File.ReadAllTextAsync(configFile));
        string Get(string name) => config.RootElement.GetProperty(name).GetString()!;
        string issuer = Get("issuer"), resource = Get("resource");
        if (!issuer.StartsWith("https://10.0.2.2:", StringComparison.Ordinal)) throw new Exception("Only for the emulator fixture");
        using var verifier = await AccessTokenVerifier.ConnectAsync(new()
        {
            Issuer = issuer, ApiSecret = Get("apiSecret"), RootCertificatePath = "/fixture-tls/ca.crt",
            Callers = new Dictionary<string, CallerType> { [Get("app")] = CallerType.Person, [Get("publisher")] = CallerType.Service }
        });
        string password = File.ReadAllText("/fixture-tls/password");
        Task<AdmittedStorage> Open(string login, StorageCapability capability) => SecureConnection.OpenAdmittedAsync(
            "localhost", 5432, "notify_fixture", login, password, "/fixture-tls/ca.crt", capability, 4);
        await using var publish = await Open("fixture_secure_publisher", StorageCapability.Publisher);
        await using var devices = await Open("fixture_secure_device", StorageCapability.Recipient);
        await using var inbox = await Open("fixture_secure_inbox", StorageCapability.Recipient);
        await using var consent = await Open("fixture_secure_chooser", StorageCapability.Recipient);
        await using var work = await Open("fixture_secure_worker", StorageCapability.Worker);
        var hub = new DeviceHub();
        var builder = WebApplication.CreateSlimBuilder();
        builder.Logging.ClearProviders();
        builder.WebHost.ConfigureKestrel(k => { k.Listen(IPAddress.Any, new Uri(resource).Port, l => l.UseHttps(X509Certificate2.CreateFromPemFile("/fixture-tls/phone.crt", "/fixture-tls/phone.key"))); k.AddServerHeader = false; });
        builder.Services.AddNotifyIdentity(verifier);
        builder.Services.AddSingleton(hub);
        builder.Services.AddSingleton<IStreamAuthorizer>(new IssuerStreamAuthorizer(issuer, AccessTokenAuthentication.Scheme,
        [
            new(Get("publisherSubject"), StreamOperation.Publish, tenant, owner, publish),
            new(Get("owner"), StreamOperation.UseDevices, tenant, owner, devices),
            new(Get("owner"), StreamOperation.Replay, tenant, owner, inbox),
            new(Get("owner"), StreamOperation.ManageConsent, tenant, owner, consent)
        ]));
        await using var app = builder.Build();
        app.UseAuthentication();
        app.UseAuthorization();
        app.MapNotifyV1();
        app.MapNotifyDevicesV1();
        app.MapNotifySignInMetadata(resource, issuer);
        await app.StartAsync();
        using var stop = CancellationTokenSource.CreateLinkedTokenSource(app.Lifetime.ApplicationStopping);
        var worker = new DeliveryWorker(new AdmittedDeliveryStore(work), hub, tenant).RunAsync(stop.Token);
        Console.WriteLine("SERVING");
        await Task.WhenAny(worker, app.WaitForShutdownAsync());
        await stop.CancelAsync();
        await worker;
    }
}
