using System.Collections.Concurrent;
using System.Globalization;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using AstroObservatory.Data;
using AstroObservatory.Models;

namespace AstroObservatory.Services;

public sealed class AdminAuthService
{
    public const string SessionCookieName = "astro_admin_session";
    private const string PasswordHashKey = "admin_password_hash";
    private const string SessionSecretKey = "admin_session_secret";

    private const int Pbkdf2Iterations = 100_000;
    private const int SaltSizeBytes = 16;
    private const int HashSizeBytes = 32;
    private const int SessionSecretSizeBytes = 32;
    private const int PasswordVersionHexLength = 16;
    private static readonly TimeSpan SessionLifetime = TimeSpan.FromDays(14);

    private const int MaxFailedAttempts = 8;
    private static readonly TimeSpan RateLimitWindow = TimeSpan.FromMinutes(5);

    private readonly object _stateLock = new();
    private readonly SemaphoreSlim _dbWriteLock = new(1, 1);
    private readonly ConcurrentDictionary<string, List<DateTimeOffset>> _failedAttemptsByIp = new(StringComparer.Ordinal);

    private string? _passwordHash;
    private byte[] _sessionSecret = Array.Empty<byte>();

    public bool IsSetupRequired
    {
        get
        {
            lock (_stateLock)
            {
                return string.IsNullOrWhiteSpace(_passwordHash);
            }
        }
    }

    public void Initialize(ObservatoryDbContext db)
    {
        _dbWriteLock.Wait();
        try
        {
            bool dirty = false;

            var secretRec = db.AdminSettings.Find(SessionSecretKey);
            byte[]? parsedSecret = null;
            if (secretRec is not null && !string.IsNullOrWhiteSpace(secretRec.Value))
            {
                try
                {
                    var decoded = Convert.FromBase64String(secretRec.Value);
                    if (decoded.Length >= SessionSecretSizeBytes)
                    {
                        parsedSecret = decoded;
                    }
                }
                catch (FormatException)
                {
                    parsedSecret = null;
                }
            }

            if (parsedSecret is null)
            {
                parsedSecret = RandomNumberGenerator.GetBytes(SessionSecretSizeBytes);
                var secretB64 = Convert.ToBase64String(parsedSecret);
                UpsertSettingSync(db, SessionSecretKey, secretB64, secretRec);
                dirty = true;
            }

            var pwdRec = db.AdminSettings.Find(PasswordHashKey);
            var envPassword = Environment.GetEnvironmentVariable("ASTRO_ADMIN_PASSWORD");
            string? effectiveHash = pwdRec?.Value;

            if (!string.IsNullOrEmpty(envPassword))
            {
                effectiveHash = HashPassword(envPassword);
                UpsertSettingSync(db, PasswordHashKey, effectiveHash, pwdRec);
                dirty = true;
            }

            if (dirty)
            {
                db.SaveChanges();
            }

            lock (_stateLock)
            {
                _sessionSecret = parsedSecret;
                _passwordHash = string.IsNullOrWhiteSpace(effectiveHash) ? null : effectiveHash;
            }
        }
        finally
        {
            _dbWriteLock.Release();
        }
    }

    public async Task<bool> TrySetupPasswordAsync(ObservatoryDbContext db, string password)
    {
        await _dbWriteLock.WaitAsync();
        try
        {
            lock (_stateLock)
            {
                if (!string.IsNullOrWhiteSpace(_passwordHash))
                {
                    return false;
                }
            }

            var newHash = HashPassword(password);
            var existing = await db.AdminSettings.FindAsync(PasswordHashKey);
            UpsertSettingSync(db, PasswordHashKey, newHash, existing);
            await db.SaveChangesAsync();

            lock (_stateLock)
            {
                _passwordHash = newHash;
            }
            return true;
        }
        finally
        {
            _dbWriteLock.Release();
        }
    }

    public async Task UpdatePasswordAsync(ObservatoryDbContext db, string newPassword)
    {
        await _dbWriteLock.WaitAsync();
        try
        {
            var newHash = HashPassword(newPassword);
            var existing = await db.AdminSettings.FindAsync(PasswordHashKey);
            UpsertSettingSync(db, PasswordHashKey, newHash, existing);
            await db.SaveChangesAsync();

            lock (_stateLock)
            {
                _passwordHash = newHash;
            }
        }
        finally
        {
            _dbWriteLock.Release();
        }
    }

    public bool VerifyCurrentPassword(string? password)
    {
        if (string.IsNullOrEmpty(password)) return false;

        string? storedHash;
        lock (_stateLock)
        {
            storedHash = _passwordHash;
        }

        if (string.IsNullOrWhiteSpace(storedHash)) return false;
        return VerifyPasswordHash(password, storedHash);
    }

    public void SetSessionCookie(HttpContext ctx)
    {
        string? passwordHash;
        byte[] secret;
        lock (_stateLock)
        {
            passwordHash = _passwordHash;
            secret = _sessionSecret;
        }

        if (string.IsNullOrWhiteSpace(passwordHash) || secret.Length == 0)
        {
            throw new InvalidOperationException("Admin authentication is not initialized.");
        }

        var expUnix = DateTimeOffset.UtcNow.Add(SessionLifetime).ToUnixTimeSeconds()
            .ToString(CultureInfo.InvariantCulture);
        var pwdVer = ComputePasswordVersion(passwordHash);
        var payload = $"{expUnix}.{pwdVer}";
        var sigBytes = ComputeHmac(payload, secret);
        var token = $"{payload}.{Base64UrlEncode(sigBytes)}";

        ctx.Response.Cookies.Append(SessionCookieName, token, BuildCookieOptions(ctx, includeMaxAge: true));
    }

    public void ClearSessionCookie(HttpContext ctx)
    {
        ctx.Response.Cookies.Delete(SessionCookieName, BuildCookieOptions(ctx, includeMaxAge: false));
    }

    public bool IsAdmin(HttpContext ctx)
    {
        if (!ctx.Request.Cookies.TryGetValue(SessionCookieName, out var token) ||
            string.IsNullOrWhiteSpace(token))
        {
            return false;
        }

        string? passwordHash;
        byte[] secret;
        lock (_stateLock)
        {
            passwordHash = _passwordHash;
            secret = _sessionSecret;
        }

        if (string.IsNullOrWhiteSpace(passwordHash) || secret.Length == 0)
        {
            return false;
        }

        var parts = token.Split('.');
        if (parts.Length != 3) return false;

        var expStr = parts[0];
        var pwdVer = parts[1];
        var sigStr = parts[2];

        if (!long.TryParse(expStr, NumberStyles.None, CultureInfo.InvariantCulture, out var expUnix))
            return false;

        if (expUnix <= DateTimeOffset.UtcNow.ToUnixTimeSeconds())
            return false;

        if (!TryBase64UrlDecode(sigStr, out var providedSig))
            return false;

        var payload = $"{expStr}.{pwdVer}";
        var expectedSig = ComputeHmac(payload, secret);
        if (providedSig.Length != expectedSig.Length ||
            !CryptographicOperations.FixedTimeEquals(providedSig, expectedSig))
        {
            return false;
        }

        var expectedPwdVerBytes = Encoding.UTF8.GetBytes(ComputePasswordVersion(passwordHash));
        var providedPwdVerBytes = Encoding.UTF8.GetBytes(pwdVer);
        return expectedPwdVerBytes.Length == providedPwdVerBytes.Length &&
               CryptographicOperations.FixedTimeEquals(providedPwdVerBytes, expectedPwdVerBytes);
    }

    public bool IsRateLimited(HttpContext ctx)
    {
        var key = GetClientIpKey(ctx);
        if (!_failedAttemptsByIp.TryGetValue(key, out var attempts))
            return false;

        var cutoff = DateTimeOffset.UtcNow - RateLimitWindow;
        lock (attempts)
        {
            attempts.RemoveAll(t => t <= cutoff);
            return attempts.Count >= MaxFailedAttempts;
        }
    }

    public void RecordFailedAttempt(HttpContext ctx)
    {
        var key = GetClientIpKey(ctx);
        var now = DateTimeOffset.UtcNow;
        var cutoff = now - RateLimitWindow;

        var attempts = _failedAttemptsByIp.GetOrAdd(key, _ => new List<DateTimeOffset>());
        lock (attempts)
        {
            attempts.RemoveAll(t => t <= cutoff);
            attempts.Add(now);
        }

        if (_failedAttemptsByIp.Count > 512)
        {
            PruneStaleRateLimitBuckets(cutoff);
        }
    }

    public void ClearFailedAttempts(HttpContext ctx)
    {
        var key = GetClientIpKey(ctx);
        _failedAttemptsByIp.TryRemove(key, out _);
    }

    private static readonly object LocalPrefixCacheLock = new();
    private static DateTimeOffset _localPrefixesExpiresUtc = DateTimeOffset.MinValue;
    private static HashSet<ulong> _cachedLocalIpv6Prefixes64 = new();

    public static bool IsLoopbackRequest(HttpContext ctx)
    {
        var ip = ctx.Connection.RemoteIpAddress;
        if (ip is null) return false;
        if (ip.IsIPv4MappedToIPv6) ip = ip.MapToIPv4();
        return IPAddress.IsLoopback(ip);
    }

    public static bool IsPrivateLanOrLoopback(HttpContext ctx)
    {
        var ip = ctx.Connection.RemoteIpAddress;
        if (ip is null) return false;
        if (ip.IsIPv4MappedToIPv6) ip = ip.MapToIPv4();

        if (IPAddress.IsLoopback(ip)) return true;

        if (ip.AddressFamily == AddressFamily.InterNetwork)
        {
            var b = ip.GetAddressBytes();
            if (b[0] == 10) return true; // 10.0.0.0/8
            if (b[0] == 172 && b[1] >= 16 && b[1] <= 31) return true; // 172.16.0.0/12
            if (b[0] == 192 && b[1] == 168) return true; // 192.168.0.0/16
            return false;
        }

        if (ip.AddressFamily == AddressFamily.InterNetworkV6)
        {
            if (ip.IsIPv6LinkLocal) return true; // fe80::/10
            var b = ip.GetAddressBytes();
            if ((b[0] & 0xFE) == 0xFC) return true; // fc00::/7 (ULA)
            if (b[0] == 0xFE && (b[1] & 0xC0) == 0x80) return true; // fe80::/10
            if (IsSameLocalIpv6Prefix64(b)) return true; // Same local SLAAC /64 LAN segment
            return false;
        }

        return false;
    }

    private static bool IsSameLocalIpv6Prefix64(byte[] ipv6Bytes)
    {
        if (ipv6Bytes.Length != 16) return false;
        ulong prefix = BitConverter.ToUInt64(ipv6Bytes, 0);
        if (prefix == 0) return false;

        var now = DateTimeOffset.UtcNow;
        HashSet<ulong> prefixes;
        lock (LocalPrefixCacheLock)
        {
            if (now >= _localPrefixesExpiresUtc)
            {
                _cachedLocalIpv6Prefixes64 = EnumerateLocalIpv6Prefixes64();
                _localPrefixesExpiresUtc = now.AddSeconds(60);
            }
            prefixes = _cachedLocalIpv6Prefixes64;
        }

        return prefixes.Contains(prefix);
    }

    private static HashSet<ulong> EnumerateLocalIpv6Prefixes64()
    {
        var set = new HashSet<ulong>();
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
                    if (addr.AddressFamily != AddressFamily.InterNetworkV6 ||
                        IPAddress.IsLoopback(addr) ||
                        addr.IsIPv6LinkLocal ||
                        addr.IsIPv6Multicast ||
                        addr.IsIPv6Teredo)
                    {
                        continue;
                    }

                    var bytes = addr.GetAddressBytes();
                    if (bytes.Length == 16)
                    {
                        set.Add(BitConverter.ToUInt64(bytes, 0));
                    }
                }
            }
        }
        catch
        {
            // Ignore interface enumeration issues
        }
        return set;
    }

    private static string HashPassword(string password)
    {
        var salt = RandomNumberGenerator.GetBytes(SaltSizeBytes);
        var hash = Rfc2898DeriveBytes.Pbkdf2(
            Encoding.UTF8.GetBytes(password),
            salt,
            Pbkdf2Iterations,
            HashAlgorithmName.SHA256,
            HashSizeBytes);

        return $"pbkdf2_sha256${Pbkdf2Iterations}${Convert.ToBase64String(salt)}${Convert.ToBase64String(hash)}";
    }

    private static bool VerifyPasswordHash(string password, string storedHash)
    {
        var parts = storedHash.Split('$');
        if (parts.Length != 4 || !string.Equals(parts[0], "pbkdf2_sha256", StringComparison.Ordinal))
            return false;

        if (!int.TryParse(parts[1], NumberStyles.None, CultureInfo.InvariantCulture, out int iterations) ||
            iterations <= 0)
            return false;

        try
        {
            var salt = Convert.FromBase64String(parts[2]);
            var expectedHash = Convert.FromBase64String(parts[3]);
            var actualHash = Rfc2898DeriveBytes.Pbkdf2(
                Encoding.UTF8.GetBytes(password),
                salt,
                iterations,
                HashAlgorithmName.SHA256,
                expectedHash.Length);

            return actualHash.Length == expectedHash.Length &&
                   CryptographicOperations.FixedTimeEquals(actualHash, expectedHash);
        }
        catch (FormatException)
        {
            return false;
        }
    }

    private static string ComputePasswordVersion(string passwordHash)
    {
        var digest = SHA256.HashData(Encoding.UTF8.GetBytes(passwordHash));
        return Convert.ToHexString(digest)[..PasswordVersionHexLength].ToLowerInvariant();
    }

    private static byte[] ComputeHmac(string payload, byte[] secret)
    {
        using var hmac = new HMACSHA256(secret);
        return hmac.ComputeHash(Encoding.UTF8.GetBytes(payload));
    }

    private static CookieOptions BuildCookieOptions(HttpContext ctx, bool includeMaxAge)
    {
        var opts = new CookieOptions
        {
            HttpOnly = true,
            SameSite = SameSiteMode.Lax,
            Path = "/",
            Secure = ctx.Request.IsHttps
        };
        if (includeMaxAge)
        {
            opts.MaxAge = SessionLifetime;
        }
        return opts;
    }

    private static string Base64UrlEncode(byte[] bytes)
    {
        return Convert.ToBase64String(bytes)
            .TrimEnd('=')
            .Replace('+', '-')
            .Replace('/', '_');
    }

    private static bool TryBase64UrlDecode(string input, out byte[] bytes)
    {
        bytes = Array.Empty<byte>();
        if (string.IsNullOrWhiteSpace(input)) return false;

        var s = input.Replace('-', '+').Replace('_', '/');
        switch (s.Length % 4)
        {
            case 2: s += "=="; break;
            case 3: s += "="; break;
            case 1: return false;
        }

        try
        {
            bytes = Convert.FromBase64String(s);
            return true;
        }
        catch (FormatException)
        {
            return false;
        }
    }

    private static string GetClientIpKey(HttpContext ctx)
    {
        var ip = ctx.Connection.RemoteIpAddress;
        if (ip is null) return "unknown";
        if (ip.IsIPv4MappedToIPv6) ip = ip.MapToIPv4();

        // Bucket non-loopback IPv6 addresses by /64 subnet prefix to prevent brute-force rotation across a /64 block
        if (ip.AddressFamily == AddressFamily.InterNetworkV6 && !IPAddress.IsLoopback(ip))
        {
            var bytes = ip.GetAddressBytes();
            if (bytes.Length == 16)
            {
                return $"v6_64:{Convert.ToHexString(bytes.AsSpan(0, 8))}";
            }
        }

        return ip.ToString();
    }

    private void PruneStaleRateLimitBuckets(DateTimeOffset cutoff)
    {
        foreach (var kvp in _failedAttemptsByIp)
        {
            lock (kvp.Value)
            {
                kvp.Value.RemoveAll(t => t <= cutoff);
                if (kvp.Value.Count == 0)
                {
                    _failedAttemptsByIp.TryRemove(kvp.Key, out _);
                }
            }
        }
    }

    private static void UpsertSettingSync(
        ObservatoryDbContext db,
        string key,
        string value,
        AdminSettingRecord? existing)
    {
        if (existing is null)
        {
            db.AdminSettings.Add(new AdminSettingRecord
            {
                Key = key,
                Value = value,
                UpdatedUtc = DateTime.UtcNow
            });
        }
        else
        {
            existing.Value = value;
            existing.UpdatedUtc = DateTime.UtcNow;
        }
    }
}
