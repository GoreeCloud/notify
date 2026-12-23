using System.Net;
using Npgsql;
using NpgsqlTypes;

namespace GoreeCloud.Notify.Postgres;

public enum StorageCapability { Publisher, Recipient, Worker }
public enum ConnectionFailure { InvalidConfiguration, Unavailable, RejectedPrincipal }

public sealed class ConnectionAdmissionException(ConnectionFailure failure)
    : Exception("Notify storage connection refused: " + failure)
{
    public ConnectionFailure Failure { get; } = failure;
}

/// <summary>
/// Trusted host only. Explicit endpoint, secret, CA and a single capability.
/// No raw connection string, fallback endpoint or application identity assertion.
/// </summary>
public static class SecureConnection
{
    public static async Task<AdmittedStorage> OpenAdmittedAsync(string host, int port, string database,
        string username, string password, string rootCertificatePath, StorageCapability capability,
        int maxPoolSize = 8, CancellationToken cancellationToken = default)
    {
        var source = await OpenAsync(host, port, database, username, password, rootCertificatePath,
            capability, maxPoolSize, cancellationToken).ConfigureAwait(false);
        return new AdmittedStorage(source, username, capability);
    }

    private static bool SafeIdentifier(string? value) => value is { Length: > 0 and <= 63 } &&
        value.All(c => char.IsAsciiLetterOrDigit(c) || c is '_' or '-');

    private static bool SafeHost(string? host) => host is { Length: > 0 and <= 253 } &&
        !host.Any(char.IsWhiteSpace) && !host.Contains(',') && !host.Contains('/') &&
        (IPAddress.TryParse(host, out _) || Uri.CheckHostName(host) == UriHostNameType.Dns);

    public static async Task<NpgsqlDataSource> OpenAsync(string host, int port, string database,
        string username, string password, string rootCertificatePath, StorageCapability capability,
        int maxPoolSize = 8, CancellationToken cancellationToken = default)
    {
        cancellationToken.ThrowIfCancellationRequested();
        if (!SafeHost(host) || port is < 1 or > 65535 || !SafeIdentifier(database) ||
            !SafeIdentifier(username) || string.IsNullOrEmpty(password) || password.Length > 4096 ||
            password.Contains('\0') || string.IsNullOrWhiteSpace(rootCertificatePath) ||
            !Path.IsPathFullyQualified(rootCertificatePath) || !File.Exists(rootCertificatePath) ||
            !Enum.IsDefined(capability) || maxPoolSize is < 1 or > 32)
            throw new ConnectionAdmissionException(ConnectionFailure.InvalidConfiguration);
        var group = capability switch
        {
            StorageCapability.Publisher => "notify_publisher",
            StorageCapability.Recipient => "notify_recipient",
            StorageCapability.Worker => "notify_worker",
            _ => throw new ConnectionAdmissionException(ConnectionFailure.InvalidConfiguration)
        };
        if (username.StartsWith("pg_", StringComparison.Ordinal) ||
            username is "postgres" or "notify_access_owner" or "notify_publisher" or "notify_recipient" or "notify_worker")
            throw new ConnectionAdmissionException(ConnectionFailure.RejectedPrincipal);

        NpgsqlDataSource? source = null;
        try
        {
            var settings = new NpgsqlConnectionStringBuilder
            {
                Host = host, Port = port, Database = database, Username = username, Password = password,
                SslMode = SslMode.VerifyFull, RootCertificate = rootCertificatePath,
                ChannelBinding = ChannelBinding.Require, GssEncryptionMode = GssEncryptionMode.Disable,
                Timeout = 5, CommandTimeout = 10, Pooling = true, MinPoolSize = 0, MaxPoolSize = maxPoolSize,
                Enlist = false, Multiplexing = false, NoResetOnClose = false,
                IncludeErrorDetail = false, LogParameters = false, PersistSecurityInfo = false,
                ApplicationName = "notify-storage"
            };
            source = NpgsqlDataSource.Create(settings.ConnectionString);
            // Verify the actual authenticated role and its effective memberships, not a supplied label.
            // This admission is a point-in-time check; DB wrapper authorization remains per operation.
            await using var command = source.CreateCommand("""
                SELECT EXISTS (
                  SELECT 1 FROM pg_catalog.pg_roles r
                  JOIN pg_catalog.pg_database d ON d.datname=current_database()
                  WHERE r.rolname=session_user AND r.rolname=$1 AND current_user=session_user
                    AND r.rolcanlogin AND NOT (r.rolsuper OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication OR r.rolbypassrls)
                    AND d.datdba<>r.oid
                    AND pg_catalog.pg_has_role(r.oid,$2,'USAGE')
                    AND NOT EXISTS (
                      SELECT 1 FROM pg_catalog.pg_roles other
                      WHERE other.oid<>r.oid AND other.rolname<>$2
                        AND pg_catalog.pg_has_role(r.oid,other.oid,'MEMBER')
                    )
                    AND NOT pg_catalog.has_schema_privilege(r.oid,'notify','USAGE')
                    AND NOT pg_catalog.has_schema_privilege(r.oid,'notify_access','CREATE')
                    AND EXISTS (SELECT 1 FROM pg_catalog.pg_stat_ssl s WHERE s.pid=pg_catalog.pg_backend_pid() AND s.ssl)
                )
                """);
            command.Parameters.Add(new NpgsqlParameter { NpgsqlDbType = NpgsqlDbType.Text, Value = username });
            command.Parameters.Add(new NpgsqlParameter { NpgsqlDbType = NpgsqlDbType.Text, Value = group });
            if (await command.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false) is not true)
                throw new ConnectionAdmissionException(ConnectionFailure.RejectedPrincipal);
            var admitted = source;
            source = null;
            return admitted;
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested) { throw; }
        catch (ConnectionAdmissionException) { throw; }
        // Said by the verified database itself: wrong password, unknown login or no access. Waiting does not help.
        catch (PostgresException e) when (e.SqlState is "28P01" or "28000" && !cancellationToken.IsCancellationRequested)
        { throw new ConnectionAdmissionException(ConnectionFailure.RejectedPrincipal); }
        catch (Exception e) when (e is NpgsqlException or TimeoutException or ArgumentException or IOException or UnauthorizedAccessException or System.Security.Authentication.AuthenticationException)
        {
            cancellationToken.ThrowIfCancellationRequested();
            throw new ConnectionAdmissionException(ConnectionFailure.Unavailable);
        }
        finally
        {
            if (source is not null) await source.DisposeAsync().ConfigureAwait(false);
        }
    }
}

/// <summary>Opaque capability handle created only after the existing secure connection admission.
/// The trusted host owns disposal; this is not an application identity or a revocation service.</summary>
public sealed class AdmittedStorage : IAsyncDisposable
{
    private readonly NpgsqlDataSource source;
    internal AdmittedStorage(NpgsqlDataSource source, string login, StorageCapability capability)
    {
        this.source = source;
        Login = login;
        Capability = capability;
        Store = new ScopedStore(source);
    }
    public string Login { get; }
    public StorageCapability Capability { get; }
    public ScopedStore Store { get; }
    /// <summary>True when the database answers this login. Reads nothing.</summary>
    public async Task<bool> PingAsync(CancellationToken cancellationToken = default)
    {
        // Pooled connections that the database dropped fail once each. That does not mean that it is down.
        for (int attempt = 0; attempt < 4; attempt++)
        {
            try
            {
                await using var command = source.CreateCommand("SELECT 1");
                command.CommandTimeout = 3;
                return await command.ExecuteScalarAsync(cancellationToken).ConfigureAwait(false) is 1;
            }
            catch (OperationCanceledException) { return false; }
            catch (Exception e) when (e is NpgsqlException or TimeoutException) { }
        }
        return false;
    }

    public ValueTask DisposeAsync() => source.DisposeAsync();
}
