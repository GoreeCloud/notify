using System.Security.Cryptography;
using Microsoft.IdentityModel.JsonWebTokens;
using Microsoft.IdentityModel.Tokens;

namespace GoreeCloud.Notify.Identity;

/// <summary>
/// Notify's own key at Identity (private_key_jwt, RFC 7523). Identity holds only the public half, so no shared
/// secret exists. The format is that of Identity's client-key command. Microsoft.IdentityModel does the signing.
/// </summary>
internal sealed class ClientKey : IDisposable
{
    internal const string AssertionType = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";
    // Identity accepts at most 60 seconds. This leaves room for a small clock difference.
    private static readonly TimeSpan Lifetime = TimeSpan.FromSeconds(50);
    private const string P256 = "1.2.840.10045.3.1.7";
    private const int MaxFileBytes = 4096;
    private static readonly JsonWebTokenHandler Tokens = new() { SetDefaultTimesOnTokenCreation = false };

    private readonly ECDsa key;
    private readonly SigningCredentials credentials;
    private readonly Lock gate = new();

    private ClientKey(ECDsa key)
    {
        this.key = key;
        var named = new ECDsaSecurityKey(key);
        // RFC 7638: the ID follows from the key. Identity expects the same one.
        named.KeyId = Base64UrlEncoder.Encode(named.ComputeJwkThumbprint());
        credentials = new(named, SecurityAlgorithms.EcdsaSha256);
    }

    /// <summary>Reads a PKCS #8 PEM file with one P-256 key that only its owner can read. Throws ArgumentException otherwise.</summary>
    internal static ClientKey Load(string path)
    {
        ECDsa? key = null;
        try
        {
            var file = new FileInfo(path);
            const UnixFileMode Others = UnixFileMode.GroupRead | UnixFileMode.GroupWrite | UnixFileMode.GroupExecute | UnixFileMode.OtherRead | UnixFileMode.OtherWrite | UnixFileMode.OtherExecute;
            if (!Path.IsPathFullyQualified(path) || !file.Exists || file.LinkTarget is not null || file.Length > MaxFileBytes ||
                (!OperatingSystem.IsWindows() && (file.UnixFileMode & Others) != 0)) throw Unusable();
            string text = File.ReadAllText(path);
            var found = PemEncoding.Find(text);
            if (text[found.Label] != "PRIVATE KEY" || text[..found.Location.Start.Value].Trim().Length + text[found.Location.End.Value..].Trim().Length != 0) throw Unusable();
            byte[] content = Convert.FromBase64String(text[found.Base64Data]);
            key = ECDsa.Create();
            key.ImportPkcs8PrivateKey(content, out int read);
            CryptographicOperations.ZeroMemory(content);
            if (read != content.Length || key.ExportParameters(false).Curve.Oid.Value != P256) throw Unusable();
            var ready = new ClientKey(key);
            key = null;
            return ready;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or CryptographicException or FormatException or NotSupportedException) { throw Unusable(); }
        finally { key?.Dispose(); }
    }

    /// <summary>Proves once, to one issuer, that Notify holds the key.</summary>
    internal string Proof(string clientId, string issuer, DateTimeOffset now)
    {
        var wanted = new SecurityTokenDescriptor
        {
            Issuer = clientId, Audience = issuer, TokenType = "JWT", SigningCredentials = credentials,
            IssuedAt = now.UtcDateTime, NotBefore = now.UtcDateTime, Expires = (now + Lifetime).UtcDateTime,
            Claims = new Dictionary<string, object> { ["sub"] = clientId, ["jti"] = Base64UrlEncoder.Encode(RandomNumberGenerator.GetBytes(24)) }
        };
        lock (gate) return Tokens.CreateToken(wanted); // One key object is not made for several signatures at once.
    }

    public override string ToString() => $"ClientKey({credentials.Kid})";
    // Never says why, so that nothing from the file can reach a log.
    private static ArgumentException Unusable() => new("Unusable Notify sign-in configuration: key. It needs a file with one P-256 key that only the server's account can read.");
    public void Dispose() => key.Dispose();
}
