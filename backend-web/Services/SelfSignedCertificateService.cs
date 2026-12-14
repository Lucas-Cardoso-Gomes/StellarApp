using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;

namespace AstroObservatory.Services;

public static class SelfSignedCertificateService
{
    private const string PfxFileName = "observatory-https.pfx";
    private const string CerFileName = "observatory-https.cer";
    private const string DefaultPfxPassword = "astro-observatory-local-tls";
    private const int CertificateValidityDays = 825;
    private static readonly TimeSpan RenewalThreshold = TimeSpan.FromDays(30);

    public static (X509Certificate2 Certificate, string PfxPath, string CerPath) EnsureServerCertificate(string dataDir)
    {
        var customPfx = Environment.GetEnvironmentVariable("ASTRO_TLS_PFX_PATH");
        if (!string.IsNullOrWhiteSpace(customPfx) && File.Exists(customPfx))
        {
            var customPwd = Environment.GetEnvironmentVariable("ASTRO_TLS_PFX_PASSWORD");
            var loadedCustom = LoadPfxForKestrel(customPfx, customPwd);
            return (loadedCustom, customPfx, string.Empty);
        }

        var tlsDir = Path.Combine(dataDir, "tls");
        Directory.CreateDirectory(tlsDir);

        var pfxPath = Path.Combine(tlsDir, PfxFileName);
        var cerPath = Path.Combine(tlsDir, CerFileName);

        if (File.Exists(pfxPath))
        {
            try
            {
                var existing = LoadPfxForKestrel(pfxPath, DefaultPfxPassword);
                var now = DateTime.UtcNow;
                if (existing.HasPrivateKey &&
                    existing.NotBefore.ToUniversalTime() <= now.AddHours(1) &&
                    existing.NotAfter.ToUniversalTime() > now + RenewalThreshold)
                {
                    if (!File.Exists(cerPath))
                    {
                        TryWritePublicCer(existing, cerPath);
                    }
                    return (existing, pfxPath, cerPath);
                }
                existing.Dispose();
            }
            catch
            {
                // Corrupt or unreadable PFX; regenerate cleanly below.
            }
        }

        GenerateSelfSignedFiles(pfxPath, cerPath, DefaultPfxPassword);
        var fresh = LoadPfxForKestrel(pfxPath, DefaultPfxPassword);
        return (fresh, pfxPath, cerPath);
    }

    private static X509Certificate2 LoadPfxForKestrel(string pfxPath, string? password)
    {
        try
        {
            return new X509Certificate2(
                pfxPath,
                password,
                X509KeyStorageFlags.UserKeySet | X509KeyStorageFlags.Exportable);
        }
        catch (CryptographicException)
        {
            return new X509Certificate2(
                pfxPath,
                password,
                X509KeyStorageFlags.EphemeralKeySet);
        }
    }

    private static void GenerateSelfSignedFiles(string pfxPath, string cerPath, string password)
    {
        using var rsa = RSA.Create(2048);
        var subject = new X500DistinguishedName("CN=StellarApp AstroObservatory, O=StellarApp");
        var req = new CertificateRequest(subject, rsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);

        req.CertificateExtensions.Add(
            new X509BasicConstraintsExtension(
                certificateAuthority: false,
                hasPathLengthConstraint: false,
                pathLengthConstraint: 0,
                critical: true));

        req.CertificateExtensions.Add(
            new X509KeyUsageExtension(
                X509KeyUsageFlags.DigitalSignature | X509KeyUsageFlags.KeyEncipherment,
                critical: true));

        req.CertificateExtensions.Add(
            new X509EnhancedKeyUsageExtension(
                new OidCollection { new("1.3.6.1.5.5.7.3.1") }, // TLS Web Server Authentication
                critical: false));

        req.CertificateExtensions.Add(
            new X509SubjectKeyIdentifierExtension(req.PublicKey, critical: false));

        var san = new SubjectAlternativeNameBuilder();
        san.AddDnsName("localhost");

        try
        {
            var hostName = Dns.GetHostName();
            if (!string.IsNullOrWhiteSpace(hostName) &&
                !string.Equals(hostName, "localhost", StringComparison.OrdinalIgnoreCase))
            {
                san.AddDnsName(hostName);
            }
        }
        catch
        {
            // Ignore hostname resolution issues
        }

        var addedIps = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        AddSanIp(san, addedIps, IPAddress.Loopback);
        AddSanIp(san, addedIps, IPAddress.IPv6Loopback);

        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up ||
                    ni.NetworkInterfaceType == NetworkInterfaceType.Loopback)
                {
                    continue;
                }

                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    var addr = ua.Address;
                    if (addr.AddressFamily == AddressFamily.InterNetwork)
                    {
                        AddSanIp(san, addedIps, addr);
                    }
                    else if (addr.AddressFamily == AddressFamily.InterNetworkV6 &&
                             !addr.IsIPv6Multicast &&
                             !addr.IsIPv6LinkLocal)
                    {
                        // Strip Zone/ScopeId before encoding into X.509 SAN extension
                        var cleanV6 = new IPAddress(addr.GetAddressBytes());
                        AddSanIp(san, addedIps, cleanV6);
                    }
                }
            }
        }
        catch
        {
            // Ignore interface enumeration issues
        }

        req.CertificateExtensions.Add(san.Build());

        var notBefore = DateTimeOffset.UtcNow.AddMinutes(-5);
        var notAfter = DateTimeOffset.UtcNow.AddDays(CertificateValidityDays);
        using var cert = req.CreateSelfSigned(notBefore, notAfter);

        var pfxBytes = cert.Export(X509ContentType.Pfx, password);
        var tmpPfx = $"{pfxPath}.{Environment.ProcessId}.tmp";
        File.WriteAllBytes(tmpPfx, pfxBytes);
        File.Move(tmpPfx, pfxPath, overwrite: true);

        TryWritePublicCer(cert, cerPath);
    }

    private static void AddSanIp(SubjectAlternativeNameBuilder san, HashSet<string> seen, IPAddress ip)
    {
        var key = ip.ToString();
        if (seen.Add(key))
        {
            san.AddIpAddress(ip);
        }
    }

    private static void TryWritePublicCer(X509Certificate2 cert, string cerPath)
    {
        try
        {
            var derBytes = cert.Export(X509ContentType.Cert);
            var b64 = Convert.ToBase64String(derBytes, Base64FormattingOptions.InsertLineBreaks);
            var pem = new StringBuilder()
                .AppendLine("-----BEGIN CERTIFICATE-----")
                .AppendLine(b64)
                .AppendLine("-----END CERTIFICATE-----")
                .ToString();
            File.WriteAllText(cerPath, pem, Encoding.ASCII);
        }
        catch
        {
            // Optional helper artifact; ignore write errors
        }
    }
}
