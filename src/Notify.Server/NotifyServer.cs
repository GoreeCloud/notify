using System.Net;
using System.Net.Security;
using System.Runtime.InteropServices;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using GoreeCloud.Notify.Api;
using GoreeCloud.Notify.Delivery;
using GoreeCloud.Notify.Identity;
using GoreeCloud.Notify.Postgres;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Server.Kestrel.Core;
using Microsoft.AspNetCore.Server.Kestrel.Https;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Logging.Console;

namespace GoreeCloud.Notify.Server;

/// <summary>Puts the finished parts together. Holds no rules of its own about who may do what.</summary>
internal sealed class NotifyServer
{
    private const int GrantConnections = 3, WorkerConnections = 5;
    private readonly string path;
    private readonly ILogger log;
    private readonly SemaphoreSlim reloading = new(1);
    private ServerConfig config;
    private Dictionary<GrantConfig, (string Password, StreamGrant Grant)> open = [];
    private string workerPassword = "";
    private SslStreamCertificateContext certificate;

    private NotifyServer(string path, ILogger log)
    {
        (this.path, this.log) = (path, log);
        config = ServerConfig.Load(path);
        certificate = Certificate(config.Listen);
    }

    internal static void Logging(ILoggingBuilder logging)
    {
        logging.SetMinimumLevel(LogLevel.Warning).AddFilter("GoreeCloud", LogLevel.Information);
        // Repeats what the sign-in check already logs.
        logging.AddFilter("GoreeCloud.Notify.Identity.AccessTokenHandler", LogLevel.Warning);
        // ASP.NET Core sets this up for sign-in cookies. Notify has none, so its warnings do not apply.
        logging.AddFilter("Microsoft.AspNetCore.DataProtection", LogLevel.Error);
        logging.AddSimpleConsole(o => { o.SingleLine = true; o.UseUtcTimestamp = true; o.TimestampFormat = "yyyy-MM-ddTHH:mm:ssZ "; o.ColorBehavior = LoggerColorBehavior.Disabled; });
    }

    /// <summary>Tries the settings, files, database logins and Identity once. Changes nothing.</summary>
    internal static async Task CheckAsync(string path, ILogger log)
    {
        var server = new NotifyServer(path, log);
        using var verifier = await server.VerifierAsync(default);
        var storage = new List<AdmittedStorage>();
        try
        {
            await server.PrepareAsync(server.config, storage, default);
            storage.Add(await server.WorkerAsync(server.config, default));
            if (server.config.Maintenance is { } m) storage.Add(await Open(server.config, m.Login, StorageCapability.Worker, 1, default));
        }
        finally { foreach (var s in storage) await s.DisposeAsync(); }
        log.LogInformation("The settings work: {Grants} grants, Identity and the database answered.", server.config.Grants.Length);
    }

    internal static async Task RunAsync(string path, ILogger log)
    {
        var server = new NotifyServer(path, log);
        using var starting = new CancellationTokenSource();
        Func<Task>? reload = null;
        // Until the web server takes over, a stop request ends the waiting below.
        void Stop(PosixSignalContext signal) { signal.Cancel = true; starting.Cancel(); }
        using var hangup = PosixSignalRegistration.Create(PosixSignal.SIGHUP, signal => { signal.Cancel = true; if (Volatile.Read(ref reload) is { } r) _ = r(); });
        var term = PosixSignalRegistration.Create(PosixSignal.SIGTERM, Stop);
        var interrupt = PosixSignalRegistration.Create(PosixSignal.SIGINT, Stop);
        try
        {
            using var verifier = await server.Wait("Identity", server.VerifierAsync, starting.Token);
            var first = await server.Wait("the database", async ct =>
            {
                var added = new List<AdmittedStorage>();
                try { return await server.PrepareAsync(server.config, added, ct); }
                catch { foreach (var s in added) await s.DisposeAsync(); throw; }
            }, starting.Token);
            server.open = first;
            await using var live = new LiveStreamAuthorizer(server.config.Identity.Issuer, AccessTokenAuthentication.Scheme, first.Values.Select(v => v.Grant));
            var worker = await server.Wait("the database", ct => server.WorkerAsync(server.config, ct), starting.Token);
            var housekeeping = server.config.Maintenance is not { } m ? null
                : await server.Wait("the database", ct => Open(server.config, m.Login, StorageCapability.Worker, 1, ct), starting.Token);

            var hub = new DeviceHub();
            // Empty on purpose: no settings from the environment or from files other than the one named.
            var builder = WebApplication.CreateEmptyBuilder(new());
            Logging(builder.Logging);
            builder.WebHost.UseKestrelCore().ConfigureKestrel(server.Kestrel);
            builder.Services.AddRouting();
            builder.Services.Configure<HostOptions>(o => o.ShutdownTimeout = TimeSpan.FromSeconds(8));
            builder.Services.AddNotifyIdentity(verifier);
            builder.Services.AddSingleton(hub);
            builder.Services.AddSingleton<IStreamAuthorizer>(live);
            builder.Services.AddSingleton(new NotifyLimits(new()));
            builder.Services.AddSingleton(s => new DeliveryService(hub, server.config.Tenant, worker, s.GetRequiredService<ILogger<DeliveryService>>()));
            builder.Services.AddHostedService(s => s.GetRequiredService<DeliveryService>());
            if (housekeeping is not null) builder.Services.AddHostedService(s => new MaintenanceService(server.config.Maintenance!, server.config.Tenant, housekeeping, s.GetRequiredService<ILogger<MaintenanceService>>()));
            await using var app = builder.Build();
            app.UseAuthentication();
            app.UseAuthorization();
            app.MapNotifyV1();
            app.MapNotifyDevicesV1();
            if (server.config.PublicAddress is { } address) app.MapNotifySignInMetadata(address, server.config.Identity.Issuer);
            var delivery = app.Services.GetRequiredService<DeliveryService>();
            Health(app, delivery);

            term.Dispose();
            interrupt.Dispose();
            starting.Token.ThrowIfCancellationRequested();
            await app.StartAsync();
            Volatile.Write(ref reload, () => server.ReloadAsync(live, delivery));
            log.LogInformation("Notify is running with {Grants} grants.", server.config.Grants.Length);
            await app.WaitForShutdownAsync();
            Volatile.Write(ref reload, null);
            log.LogInformation("Notify has stopped.");
        }
        catch (OperationCanceledException) when (starting.IsCancellationRequested) { log.LogInformation("Stopped before Notify was ready."); }
        finally { term.Dispose(); interrupt.Dispose(); }
    }

    private void Kestrel(KestrelServerOptions kestrel)
    {
        kestrel.AddServerHeader = false;
        var limits = kestrel.Limits;
        limits.MaxConcurrentConnections = 2048; // DeviceHub allows 1,024 open streams.
        limits.MaxRequestBodySize = 32 * 1024;  // The endpoints accept 20 KiB and say so themselves.
        limits.MaxRequestHeadersTotalSize = 16 * 1024;
        limits.MaxRequestHeaderCount = 50;
        limits.MaxRequestLineSize = 4 * 1024;
        limits.RequestHeadersTimeout = TimeSpan.FromSeconds(10);
        limits.KeepAliveTimeout = TimeSpan.FromMinutes(2);
        limits.Http2.MaxStreamsPerConnection = 32;
        limits.Http2.KeepAlivePingDelay = TimeSpan.FromSeconds(30);
        kestrel.Listen(IPAddress.Parse(config.Listen.Address), config.Listen.Port, listen =>
        {
            listen.Protocols = HttpProtocols.Http1AndHttp2;
            listen.UseHttps(new TlsHandshakeCallbackOptions
            {
                HandshakeTimeout = TimeSpan.FromSeconds(10),
                OnConnection = _ => ValueTask.FromResult(new SslServerAuthenticationOptions
                {
                    ServerCertificateContext = Volatile.Read(ref certificate), EnabledSslProtocols = SslProtocols.Tls12 | SslProtocols.Tls13
                })
            });
        });
    }

    // Open to anyone who can reach the server, so the answers say nothing but one word.
    private static void Health(WebApplication app, DeliveryService delivery)
    {
        IResult Status(HttpContext context, bool good, string word)
        {
            context.Response.Headers.CacheControl = "no-store";
            return Results.Json(new { status = good ? word : "not_" + word }, statusCode: good ? 200 : 503);
        }
        var gate = new SemaphoreSlim(1);
        long asked = long.MinValue / 2;
        bool ready = false;
        app.MapGet("/health/live", (HttpContext context) => Status(context, true, "live")).AllowAnonymous();
        app.MapGet("/health/ready", async (HttpContext context) =>
        {
            // One question to the database every two seconds, however often this is called.
            await gate.WaitAsync(context.RequestAborted);
            try
            {
                if (Environment.TickCount64 - asked > 2000)
                {
                    using var limit = new CancellationTokenSource(TimeSpan.FromSeconds(3));
                    ready = await delivery.WorkingAsync(limit.Token);
                    asked = Environment.TickCount64;
                }
                return Status(context, ready, "ready");
            }
            finally { gate.Release(); }
        }).AllowAnonymous();
    }

    /// <summary>Applies changed grants, passwords and the certificate. Any problem leaves everything as it was.</summary>
    private async Task ReloadAsync(LiveStreamAuthorizer live, DeliveryService delivery)
    {
        await reloading.WaitAsync();
        try
        {
            var next = ServerConfig.Load(path);
            if (next.Fixed() != config.Fixed()) throw new ConfigException("only grants, passwords and the certificate can change while Notify runs. Restart it for the rest.");
            var renewed = Certificate(next.Listen);
            var added = new List<AdmittedStorage>();
            Task closed;
            Dictionary<GrantConfig, (string Password, StreamGrant Grant)> prepared;
            AdmittedStorage? worker = null;
            string password = next.Password(next.WorkerLogin), before = workerPassword;
            try
            {
                prepared = await PrepareAsync(next, added, default);
                if (password != before) worker = await WorkerAsync(next, default);
                closed = live.ReplaceAsync(prepared.Values.Select(v => v.Grant));
            }
            catch
            {
                workerPassword = before;
                foreach (var s in added) await s.DisposeAsync();
                if (worker is not null) await worker.DisposeAsync();
                throw;
            }
            (config, open) = (next, prepared);
            Volatile.Write(ref certificate, renewed);
            if (worker is not null) delivery.Replace(worker);
            log.LogInformation("Reloaded: {Grants} grants, {Added} new or changed.", next.Grants.Length, added.Count);
            await closed;
        }
        catch (ObjectDisposedException) { } // Stopping.
        catch (Exception e) { log.LogError("Reload refused, nothing changed: {Problem}", Describe(e)); }
        finally { reloading.Release(); }
    }

    /// <summary>What to tell the operator. Unexpected errors show their type only, because their text could hold anything.</summary>
    internal static string Describe(Exception e) => e switch
    {
        ConfigException or ConnectionAdmissionException or ArgumentException => e.Message,
        AccessTokenException a => $"Identity did not answer correctly ({a.Reason}).",
        _ => "unexpected error " + e.GetType().Name + "."
    };

    private Task<AccessTokenVerifier> VerifierAsync(CancellationToken ct) => AccessTokenVerifier.ConnectAsync(new()
    {
        Issuer = config.Identity.Issuer, ApiKeyPath = config.Identity.KeyFile,
        ApiSecret = config.Identity.SecretFile is { } secret ? ServerConfig.Secret(secret, "The Identity secret file") : null,
        Callers = config.Identity.Callers, RootCertificatePath = config.Identity.RootCertificate
    }, ct);

    // Unchanged grants keep their open connections, so nobody else notices a reload.
    private async Task<Dictionary<GrantConfig, (string Password, StreamGrant Grant)>> PrepareAsync(ServerConfig wanted, List<AdmittedStorage> added, CancellationToken ct)
    {
        var next = new Dictionary<GrantConfig, (string Password, StreamGrant Grant)>();
        foreach (var grant in wanted.Grants)
        {
            string password = wanted.Password(grant.Login);
            if (open.TryGetValue(grant, out var same) && same.Password == password) { next.Add(grant, same); continue; }
            var operation = ServerConfig.Operation(grant);
            var storage = await Open(wanted, grant.Login, operation == StreamOperation.Publish ? StorageCapability.Publisher : StorageCapability.Recipient, GrantConnections, ct);
            added.Add(storage);
            next.Add(grant, (password, new(grant.Subject, operation, wanted.Tenant, grant.Recipient, storage)));
        }
        return next;
    }

    private async Task<AdmittedStorage> WorkerAsync(ServerConfig wanted, CancellationToken ct)
    {
        string password = wanted.Password(wanted.WorkerLogin);
        var storage = await Open(wanted, wanted.WorkerLogin, StorageCapability.Worker, WorkerConnections, ct);
        workerPassword = password;
        return storage;
    }

    private static async Task<AdmittedStorage> Open(ServerConfig c, string login, StorageCapability capability, int connections, CancellationToken ct)
    {
        try { return await SecureConnection.OpenAdmittedAsync(c.Database.Host, c.Database.Port, c.Database.Name, login, c.Password(login), c.Database.RootCertificate, capability, connections, ct); }
        catch (ConnectionAdmissionException e) when (e.Failure != ConnectionFailure.Unavailable)
        { throw new ConfigException($"Database login '{login}' cannot be used as a {capability.ToString().ToLowerInvariant()} ({e.Failure})."); }
    }

    // After a power cut everything starts at once, in any order. Wait for what is only late; stop for what is wrong.
    private async Task<T> Wait<T>(string what, Func<CancellationToken, Task<T>> attempt, CancellationToken ct)
    {
        for (int tries = 0; ; tries++)
        {
            try { return await attempt(ct); }
            catch (Exception e) when (e is ConnectionAdmissionException { Failure: ConnectionFailure.Unavailable } or AccessTokenException { Failure: AccessFailure.Unavailable })
            {
                if (tries % 12 == 0) log.LogWarning("Waiting for {What}: {Problem}", what, Describe(e));
                await Task.Delay(TimeSpan.FromSeconds(5), ct);
            }
        }
    }

    private static SslStreamCertificateContext Certificate(ListenConfig listen)
    {
        try
        {
            var leaf = X509Certificate2.CreateFromPemFile(listen.Certificate, listen.Key);
            if (leaf.NotAfter.ToUniversalTime() <= DateTime.UtcNow) throw new ConfigException("listen.certificate has expired.");
            var chain = new X509Certificate2Collection();
            chain.ImportFromPemFile(listen.Certificate);
            return SslStreamCertificateContext.Create(leaf, chain, offline: true);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or CryptographicException or ArgumentException)
        { throw new ConfigException($"listen.certificate and listen.key cannot be used ({e.GetType().Name})."); }
    }

    /// <summary>Asks the running server whether it is ready. For container health checks.</summary>
    internal static async Task<bool> HealthyAsync(string path)
    {
        var listen = ServerConfig.Load(path).Listen;
        var address = IPAddress.Parse(listen.Address);
        if (address.Equals(IPAddress.Any)) address = IPAddress.Loopback;
        if (address.Equals(IPAddress.IPv6Any)) address = IPAddress.IPv6Loopback;
        // This asks its own computer for one public word and sends nothing, so the certificate's name does not matter.
        using var http = new HttpClient(new SocketsHttpHandler { UseProxy = false, SslOptions = { RemoteCertificateValidationCallback = (_, _, _, _) => true } }) { Timeout = TimeSpan.FromSeconds(5) };
        try { return (await http.GetAsync(new UriBuilder("https", address.ToString(), listen.Port, "/health/ready").Uri)).IsSuccessStatusCode; }
        catch (Exception e) when (e is HttpRequestException or OperationCanceledException) { return false; }
    }
}
