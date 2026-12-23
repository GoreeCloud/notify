using System.Net;
using System.Text.Json;
using System.Text.Json.Serialization;
using GoreeCloud.Notify.Api;
using GoreeCloud.Notify.Identity;

namespace GoreeCloud.Notify.Server;

/// <summary>A mistake that the operator has to fix. The message never holds a secret.</summary>
internal sealed class ConfigException(string message) : Exception(message);

internal sealed record ListenConfig(string Address, int Port, string Certificate, string Key);
internal sealed record IdentityConfig(string Issuer, Dictionary<string, CallerType> Callers, string? KeyFile = null, string? SecretFile = null, string? RootCertificate = null);
internal sealed record DatabaseConfig(string Host, int Port, string Name, string RootCertificate, string PasswordDirectory);
internal sealed record GrantConfig(string Subject, string Permission, Guid Recipient, string Login);
internal sealed record MaintenanceConfig(string Login, int EveryHours, int? ExpireHeldAfterDays = null, bool RemoveDueRecords = false);

/// <summary>The one settings file. Nothing has a built-in address, and nothing is read from the environment.</summary>
internal sealed record ServerConfig(ListenConfig Listen, IdentityConfig Identity, DatabaseConfig Database, Guid Tenant,
    string WorkerLogin, GrantConfig[] Grants, MaintenanceConfig? Maintenance = null, string? PublicAddress = null)
{
    private static readonly JsonSerializerOptions Json = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase, UnmappedMemberHandling = JsonUnmappedMemberHandling.Disallow,
        RespectNullableAnnotations = true, RespectRequiredConstructorParameters = true, AllowDuplicateProperties = false,
        Converters = { new JsonStringEnumConverter(JsonNamingPolicy.CamelCase, false) }
    };
    private static readonly Dictionary<string, StreamOperation> Permissions = Enum.GetValues<StreamOperation>().ToDictionary(o => NotifyPermissions.Required(o).Scope);

    internal static ServerConfig Load(string path)
    {
        ServerConfig config;
        try
        {
            if (new FileInfo(path).Length > 1024 * 1024) throw new ConfigException("The settings file is too large.");
            config = JsonSerializer.Deserialize<ServerConfig>(File.ReadAllBytes(path), Json) ?? throw new ConfigException("The settings file is empty.");
        }
        catch (JsonException e) { throw new ConfigException($"The settings file is not valid at {e.Path ?? "$"}, line {e.LineNumber + 1}: {e.Message.Split(" Path:")[0]}"); }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { throw new ConfigException($"The settings file cannot be read ({e.GetType().Name})."); }
        config.Validate();
        return config;
    }

    private void Validate()
    {
        void Require(bool good, string problem) { if (!good) throw new ConfigException(problem); }
        Require(IPAddress.TryParse(Listen.Address, out _), "listen.address must be an IP address.");
        Require(Listen.Port is >= 1 and <= 65535, "listen.port is out of range.");
        foreach (var (name, path) in new[] { ("listen.certificate", Listen.Certificate), ("listen.key", Listen.Key), ("identity.keyFile", Identity.KeyFile ?? "/"), ("identity.secretFile", Identity.SecretFile ?? "/"),
            ("identity.rootCertificate", Identity.RootCertificate ?? "/"), ("database.rootCertificate", Database.RootCertificate), ("database.passwordDirectory", Database.PasswordDirectory) })
            Require(Path.IsPathFullyQualified(path), name + " must be a full path.");
        Require(Identity.KeyFile is null != Identity.SecretFile is null, "identity needs keyFile or secretFile, not both.");
        Require(PublicAddress is null || SignInMetadata.IsUsable(PublicAddress), "publicAddress must be the https address that people type into the app, without a slash at the end.");
        Require(Tenant != Guid.Empty, "tenant is missing.");
        Require(Grants.Length is >= 1 and <= 128, "grants needs 1 to 128 entries.");
        Require(Maintenance is null || Maintenance is { EveryHours: >= 1 and <= 168, ExpireHeldAfterDays: null or (>= 1 and <= 365) }, "maintenance is out of range.");
        var logins = new HashSet<string>(StringComparer.Ordinal);
        void Login(string login, string where)
        {
            // A login names its password file, so it must not be able to name another place.
            Require(login.Length is >= 1 and <= 63 && login.All(c => char.IsAsciiLetterOrDigit(c) || c is '_' or '-'), where + " is not a usable login name.");
            Require(logins.Add(login), $"{where} uses login '{login}' a second time. Each purpose needs its own.");
        }
        Login(WorkerLogin, "workerLogin");
        if (Maintenance is not null) Login(Maintenance.Login, "maintenance.login");
        var seen = new HashSet<(string, string)>();
        for (int i = 0; i < Grants.Length; i++)
        {
            string where = $"grants[{i}]";
            Require(Grants[i] is not null, where + " is empty.");
            var grant = Grants[i];
            Require(Permissions.ContainsKey(grant.Permission), where + ".permission is unknown.");
            Require(grant.Recipient != Guid.Empty, where + ".recipient is missing.");
            Require(seen.Add((grant.Subject, grant.Permission)), where + " repeats a subject and permission.");
            Login(grant.Login, where + ".login");
        }
    }

    internal static StreamOperation Operation(GrantConfig grant) => Permissions[grant.Permission];

    /// <summary>Everything that needs a restart to change, for comparison only.</summary>
    internal string Fixed() => JsonSerializer.Serialize(this with { Grants = [] }, Json);

    internal string Password(string login) => Secret(Path.Combine(Database.PasswordDirectory, login), $"The password file for login '{login}'");

    internal static string Secret(string path, string what)
    {
        try
        {
            string value = File.ReadAllText(path).TrimEnd('\r', '\n');
            return value.Length is >= 1 and <= 1024 ? value : throw new ConfigException(what + " is empty or too long.");
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { throw new ConfigException($"{what} cannot be read ({e.GetType().Name})."); }
    }
}
