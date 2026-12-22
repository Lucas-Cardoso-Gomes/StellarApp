using System.Collections.Concurrent;
using System.Globalization;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using AstroObservatory.Data;
using AstroObservatory.Models;
using Microsoft.EntityFrameworkCore;

namespace AstroObservatory.Services;

public sealed class AdminAuthService
{
    public const string SessionCookieName = "astro_admin_session";
    public const int MinNewPasswordLength = 10;

    private const string PasswordHashKey = "admin_password_hash";
    private const string SessionSecretKey = "admin_session_secret";
    private const string EnvPasswordFingerprintKey = "admin_env_password_fp";
    private const string PasswordGenerationKey = "admin_password_generation";

    private const int Pbkdf2Iterations = 600_000;
    private const int SaltSizeBytes = 16;
    private const int HashSizeBytes = 32;
    private const int SessionSecretSizeBytes = 32;
    private const int SessionIdSizeBytes = 16;
    private static readonly TimeSpan SessionLifetime = TimeSpan.FromDays(14);

    // Unambiguous subset of A-Z2-9 (matches ^[A-Z2-9]{8}$ per contract §2)
    private const string SetupTokenAlphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private const int SetupTokenLength = 8;

    private const int MaxFailedAttempts = 8;
    private static readonly TimeSpan RateLimitWindow = TimeSpan.FromMinutes(5);

    private readonly AppPaths _paths;
    private readonly ILogger<AdminAuthService> _logger;
    private readonly object _stateLock = new();
    private readonly SemaphoreSlim _dbWriteLock = new(1, 1);

    private readonly object _rateLimitLock = new();
    private readonly Dictionary<string, List<DateTimeOffset>> _failedAttemptsByIp = new(StringComparer.Ordinal);

    // Server-side revocable session store mirrored in SQLite AdminSessions table (sid -> expUnixSec)
    private readonly ConcurrentDictionary<string, long> _activeSessions = new(StringComparer.Ordinal);

    private string? _passwordHash;
    private string _passwordGeneration = "1";
    private byte[] _sessionSecret = Array.Empty<byte>();
    private string? _setupToken;

    public AdminAuthService(AppPaths paths, ILogger<AdminAuthService> logger)
    {
        _paths = paths;
        _logger = logger;
    }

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

            // 1. Session signing secret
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
                UpsertSettingSync(db, SessionSecretKey, Convert.ToBase64String(parsedSecret), secretRec);
                dirty = true;
            }

            // 2. Password generation (bumped only on actual password changes, not on transparent PBKDF2 upgrades)
            var genRec = db.AdminSettings.Find(PasswordGenerationKey);
            string effectiveGen = !string.IsNullOrWhiteSpace(genRec?.Value) ? genRec.Value : "1";
            if (genRec is null || string.IsNullOrWhiteSpace(genRec.Value))
            {
                UpsertSettingSync(db, PasswordGenerationKey, effectiveGen, genRec);
                dirty = true;
            }

            // 3. Password hash + ASTRO_ADMIN_PASSWORD fingerprint check
            var pwdRec = db.AdminSettings.Find(PasswordHashKey);
            var envFpRec = db.AdminSettings.Find(EnvPasswordFingerprintKey);
            var envPassword = Environment.GetEnvironmentVariable("ASTRO_ADMIN_PASSWORD");
            string? effectiveHash = pwdRec?.Value;
            bool revokeAllSessions = false;

            if (!string.IsNullOrEmpty(envPassword))
            {
                var envFp = ComputeEnvFingerprint(envPassword, parsedSecret);
                bool envChanged = !string.Equals(envFpRec?.Value, envFp, StringComparison.Ordinal);

                if (string.IsNullOrWhiteSpace(effectiveHash))
                {
                    effectiveHash = HashPassword(envPassword);
                    UpsertSettingSync(db, PasswordHashKey, effectiveHash, pwdRec);
                    UpsertSettingSync(db, EnvPasswordFingerprintKey, envFp, envFpRec);
                    dirty = true;
                }
                else if (envChanged)
                {
                    // If upgrading from a previous version where envFp wasn't recorded yet,
                    // avoid rehashing / invalidating sessions if the existing hash already matches envPassword.
                    if (envFpRec is null && VerifyPasswordHash(envPassword, effectiveHash, out _))
                    {
                        UpsertSettingSync(db, EnvPasswordFingerprintKey, envFp, envFpRec);
                        dirty = true;
                    }
                    else
                    {
                        effectiveHash = HashPassword(envPassword);
                        effectiveGen = NextGeneration(effectiveGen);
                        UpsertSettingSync(db, PasswordHashKey, effectiveHash, pwdRec);
                        UpsertSettingSync(db, EnvPasswordFingerprintKey, envFp, envFpRec);
                        UpsertSettingSync(db, PasswordGenerationKey, effectiveGen, db.AdminSettings.Find(PasswordGenerationKey));
                        revokeAllSessions = true;
                        dirty = true;
                    }
                }
                // If envFp matches, do NOT rehash and do NOT overwrite any UI-changed password.
            }
            else if (envFpRec is not null)
            {
                db.AdminSettings.Remove(envFpRec);
                dirty = true;
            }

            // 4. Prune expired sessions and hydrate in-memory active session cache
            var nowUtc = DateTime.UtcNow;
            if (revokeAllSessions)
            {
                db.Database.ExecuteSqlRaw("DELETE FROM \"AdminSessions\";");
                _activeSessions.Clear();
            }
            else
            {
                var expired = db.AdminSessions.Where(s => s.ExpiresUtc <= nowUtc).ToList();
                if (expired.Count > 0)
                {
                    db.AdminSessions.RemoveRange(expired);
                    dirty = true;
                }

                _activeSessions.Clear();
                foreach (var s in db.AdminSessions.AsNoTracking().Where(s => s.ExpiresUtc > nowUtc).ToList())
                {
                    var expUnix = new DateTimeOffset(DateTime.SpecifyKind(s.ExpiresUtc, DateTimeKind.Utc)).ToUnixTimeSeconds();
                    _activeSessions[s.SessionId] = expUnix;
                }
            }

            if (dirty)
            {
                db.SaveChanges();
            }

            string? generatedSetupToken = null;
            if (string.IsNullOrWhiteSpace(effectiveHash))
            {
                generatedSetupToken = GenerateSetupToken();
                WriteSetupTokenFile(generatedSetupToken);
                LogSetupTokenBanner(generatedSetupToken);
            }
            else
            {
                TryDeleteSetupTokenFile();
            }

            lock (_stateLock)
            {
                _sessionSecret = parsedSecret;
                _passwordHash = string.IsNullOrWhiteSpace(effectiveHash) ? null : effectiveHash;
                _passwordGeneration = effectiveGen;
                _setupToken = generatedSetupToken;
            }
        }
        finally
        {
            _dbWriteLock.Release();
        }
    }

    public bool VerifySetupToken(string? providedToken)
    {
        if (string.IsNullOrWhiteSpace(providedToken)) return false;

        string? expected;
        lock (_stateLock)
        {
            expected = _setupToken;
        }
        if (string.IsNullOrWhiteSpace(expected)) return false;

        var normalized = providedToken.Trim().ToUpperInvariant();
        var a = Encoding.UTF8.GetBytes(normalized);
        var b = Encoding.UTF8.GetBytes(expected);
        return a.Length == b.Length && CryptographicOperations.FixedTimeEquals(a, b);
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
                _setupToken = null;
            }

            TryDeleteSetupTokenFile();
            return true;
        }
        finally
        {
            _dbWriteLock.Release();
        }
    }

    /// <summary>
    /// Updates the admin password, bumps password generation, revokes all prior sessions,
    /// and creates a fresh session for the current request context.
    /// </summary>
    public async Task UpdatePasswordAndRotateSessionsAsync(
        ObservatoryDbContext db,
        HttpContext ctx,
        string newPassword)
    {
        await _dbWriteLock.WaitAsync();
        try
        {
            var newHash = HashPassword(newPassword);
            string nextGen;
            byte[] secret;
            lock (_stateLock)
            {
                nextGen = NextGeneration(_passwordGeneration);
                secret = _sessionSecret;
            }

            var existingPwd = await db.AdminSettings.FindAsync(PasswordHashKey);
            UpsertSettingSync(db, PasswordHashKey, newHash, existingPwd);

            var existingGen = await db.AdminSettings.FindAsync(PasswordGenerationKey);
            UpsertSettingSync(db, PasswordGenerationKey, nextGen, existingGen);

            await db.Database.ExecuteSqlRawAsync("DELETE FROM \"AdminSessions\";");
            _activeSessions.Clear();

            var (sid, expiresUtc, expUnix) = CreateSessionRecord(db);
            await db.SaveChangesAsync();

            _activeSessions[sid] = expUnix;

            lock (_stateLock)
            {
                _passwordHash = newHash;
                _passwordGeneration = nextGen;
                _setupToken = null;
            }

            AppendSessionCookie(ctx, sid, expUnix, nextGen, secret);
        }
        finally
        {
            _dbWriteLock.Release();
        }
    }

    /// <summary>
    /// Verifies the password against the stored hash. If valid and stored with fewer than
    /// 600,000 PBKDF2 iterations, transparently upgrades the stored hash without revoking sessions.
    /// </summary>
    public async Task<bool> VerifyCurrentPasswordAsync(ObservatoryDbContext db, string? password)
    {
        if (string.IsNullOrEmpty(password)) return false;

        string? storedHash;
        lock (_stateLock)
        {
            storedHash = _passwordHash;
        }

        if (string.IsNullOrWhiteSpace(storedHash)) return false;
        if (!VerifyPasswordHash(password, storedHash, out bool needsRehash))
            return false;

        if (needsRehash)
        {
            await _dbWriteLock.WaitAsync();
            try
            {
                string? currentHash;
                lock (_stateLock)
                {
                    currentHash = _passwordHash;
                }

                // Only upgrade if the hash hasn't been changed concurrently by another request
                if (string.Equals(currentHash, storedHash, StringComparison.Ordinal))
                {
                    var upgradedHash = HashPassword(password);
                    var existing = await db.AdminSettings.FindAsync(PasswordHashKey);
                    UpsertSettingSync(db, PasswordHashKey, upgradedHash, existing);
                    await db.SaveChangesAsync();

                    lock (_stateLock)
                    {
                        _passwordHash = upgradedHash;
                    }

                    _logger.LogInformation("Upgraded admin password hash to PBKDF2-SHA256 ({Iterations} iterations).", Pbkdf2Iterations);
                }
            }
            catch (Exception ex)
            {
                _logger.LogWarning(ex, "Failed to transparently upgrade admin password hash iterations.");
            }
            finally
            {
                _dbWriteLock.Release();
            }
        }

        return true;
    }

    public async Task CreateSessionAsync(HttpContext ctx, ObservatoryDbContext db)
    {
        await _dbWriteLock.WaitAsync();
        try
        {
            string? passwordHash;
            string gen;
            byte[] secret;
            lock (_stateLock)
            {
                passwordHash = _passwordHash;
                gen = _passwordGeneration;
                secret = _sessionSecret;
            }

            if (string.IsNullOrWhiteSpace(passwordHash) || secret.Length == 0)
            {
                throw new InvalidOperationException("Admin authentication is not initialized.");
            }

            var (sid, _, expUnix) = CreateSessionRecord(db);
            await db.SaveChangesAsync();

            _activeSessions[sid] = expUnix;
            AppendSessionCookie(ctx, sid, expUnix, gen, secret);
        }
        finally
        {
            _dbWriteLock.Release();
        }
    }

    public async Task RevokeCurrentSessionAsync(HttpContext ctx, ObservatoryDbContext db)
    {
        if (TryExtractVerifiedSessionId(ctx, out var sid))
        {
            _activeSessions.TryRemove(sid, out _);

            await _dbWriteLock.WaitAsync();
            try
            {
                var existing = await db.AdminSessions.FindAsync(sid);
                if (existing is not null)
                {
                    db.AdminSessions.Remove(existing);
                    await db.SaveChangesAsync();
                }
            }
            catch (Exception ex)
            {
                _logger.LogWarning(ex, "Failed to delete revoked session from database.");
            }
            finally
            {
                _dbWriteLock.Release();
            }
        }

        ClearSessionCookie(ctx);
    }

    public void ClearSessionCookie(HttpContext ctx)
    {
        ctx.Response.Cookies.Delete(SessionCookieName, BuildCookieOptions(ctx, includeMaxAge: false));
    }

    public bool IsAdmin(HttpContext ctx)
    {
        if (!TryExtractVerifiedSessionId(ctx, out var sid))
            return false;

        if (!_activeSessions.TryGetValue(sid, out var storedExpUnix))
            return false;

        if (storedExpUnix <= DateTimeOffset.UtcNow.ToUnixTimeSeconds())
        {
            _activeSessions.TryRemove(sid, out _);
            return false;
        }

        return true;
    }

    /// <summary>
    /// Atomically checks the per-IP rate limit and records this attempt in a single lock.
    /// Returns false if the caller is currently rate-limited (429).
    /// Call <see cref="ClearFailedAttempts"/> on authentication success.
    /// </summary>
    public bool TryAcquireAuthAttempt(HttpContext ctx)
    {
        var key = GetClientIpKey(ctx);
        var now = DateTimeOffset.UtcNow;
        var cutoff = now - RateLimitWindow;

        lock (_rateLimitLock)
        {
            if (!_failedAttemptsByIp.TryGetValue(key, out var attempts))
            {
                attempts = new List<DateTimeOffset>();
                _failedAttemptsByIp[key] = attempts;
            }

            attempts.RemoveAll(t => t <= cutoff);
            if (attempts.Count >= MaxFailedAttempts)
            {
                return false;
            }

            attempts.Add(now);

            if (_failedAttemptsByIp.Count > 512)
            {
                PruneStaleRateLimitBucketsLocked(cutoff);
            }

            return true;
        }
    }

    public void ClearFailedAttempts(HttpContext ctx)
    {
        var key = GetClientIpKey(ctx);
        lock (_rateLimitLock)
        {
            _failedAttemptsByIp.Remove(key);
        }
    }

    private bool TryExtractVerifiedSessionId(HttpContext ctx, out string sessionId)
    {
        sessionId = string.Empty;
        if (!ctx.Request.Cookies.TryGetValue(SessionCookieName, out var token) ||
            string.IsNullOrWhiteSpace(token))
        {
            return false;
        }

        string? passwordHash;
        string currentGen;
        byte[] secret;
        lock (_stateLock)
        {
            passwordHash = _passwordHash;
            currentGen = _passwordGeneration;
            secret = _sessionSecret;
        }

        if (string.IsNullOrWhiteSpace(passwordHash) || secret.Length == 0)
        {
            return false;
        }

        var parts = token.Split('.');
        if (parts.Length != 4) return false;

        var sid = parts[0];
        var expStr = parts[1];
        var genStr = parts[2];
        var sigStr = parts[3];

        if (string.IsNullOrWhiteSpace(sid) || sid.Length > 64)
            return false;

        if (!long.TryParse(expStr, NumberStyles.None, CultureInfo.InvariantCulture, out var expUnix))
            return false;

        if (expUnix <= DateTimeOffset.UtcNow.ToUnixTimeSeconds())
            return false;

        if (!TryBase64UrlDecode(sigStr, out var providedSig))
            return false;

        var payload = $"{sid}.{expStr}.{genStr}";
        var expectedSig = ComputeHmac(payload, secret);
        if (providedSig.Length != expectedSig.Length ||
            !CryptographicOperations.FixedTimeEquals(providedSig, expectedSig))
        {
            return false;
        }

        var expectedGenBytes = Encoding.UTF8.GetBytes(currentGen);
        var providedGenBytes = Encoding.UTF8.GetBytes(genStr);
        if (expectedGenBytes.Length != providedGenBytes.Length ||
            !CryptographicOperations.FixedTimeEquals(providedGenBytes, expectedGenBytes))
        {
            return false;
        }

        sessionId = sid;
        return true;
    }

    private static (string SessionId, DateTime ExpiresUtc, long ExpUnix) CreateSessionRecord(ObservatoryDbContext db)
    {
        var sid = Convert.ToHexString(RandomNumberGenerator.GetBytes(SessionIdSizeBytes)).ToLowerInvariant();
        var nowUtc = DateTime.UtcNow;
        var expiresUtc = nowUtc.Add(SessionLifetime);
        var expUnix = new DateTimeOffset(expiresUtc, TimeSpan.Zero).ToUnixTimeSeconds();

        db.AdminSessions.Add(new AdminSessionRecord
        {
            SessionId = sid,
            CreatedUtc = nowUtc,
            ExpiresUtc = expiresUtc
        });

        return (sid, expiresUtc, expUnix);
    }

    private static void AppendSessionCookie(
        HttpContext ctx,
        string sid,
        long expUnix,
        string gen,
        byte[] secret)
    {
        var expStr = expUnix.ToString(CultureInfo.InvariantCulture);
        var payload = $"{sid}.{expStr}.{gen}";
        var sigBytes = ComputeHmac(payload, secret);
        var token = $"{payload}.{Base64UrlEncode(sigBytes)}";

        ctx.Response.Cookies.Append(SessionCookieName, token, BuildCookieOptions(ctx, includeMaxAge: true));
    }

    private static string GenerateSetupToken()
    {
        var chars = new char[SetupTokenLength];
        for (int i = 0; i < SetupTokenLength; i++)
        {
            chars[i] = SetupTokenAlphabet[RandomNumberGenerator.GetInt32(SetupTokenAlphabet.Length)];
        }
        return new string(chars);
    }

    private void WriteSetupTokenFile(string token)
    {
        try
        {
            File.WriteAllText(_paths.SetupTokenPath, token + Environment.NewLine, Encoding.ASCII);
        }
        catch (Exception ex)
        {
            _logger.LogError(ex, "Could not write setup token file {Path}", _paths.SetupTokenPath);
        }
    }

    private void TryDeleteSetupTokenFile()
    {
        try
        {
            if (File.Exists(_paths.SetupTokenPath))
            {
                File.Delete(_paths.SetupTokenPath);
            }
        }
        catch (Exception ex)
        {
            _logger.LogDebug(ex, "Could not delete setup token file {Path}", _paths.SetupTokenPath);
        }
    }

    private void LogSetupTokenBanner(string token)
    {
        _logger.LogWarning(
            "========================================================================\n" +
            "  SETUP TOKEN DE ADMINISTRADOR: {Token}\n" +
            "  Salvo em: {Path}\n" +
            "  Obrigatorio para definir a primeira senha via rede local (LAN).\n" +
            "========================================================================",
            token,
            _paths.SetupTokenPath);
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

    public static string GetClientIpKey(HttpContext ctx)
    {
        var ip = ctx.Connection.RemoteIpAddress;
        if (ip is null) return "unknown";
        if (ip.IsIPv4MappedToIPv6) ip = ip.MapToIPv4();

        // Bucket non-loopback IPv6 addresses by /64 subnet prefix to prevent rotation across a /64 block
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

    private static bool VerifyPasswordHash(string password, string storedHash, out bool needsRehash)
    {
        needsRehash = false;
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

            bool ok = actualHash.Length == expectedHash.Length &&
                      CryptographicOperations.FixedTimeEquals(actualHash, expectedHash);
            if (ok && iterations < Pbkdf2Iterations)
            {
                needsRehash = true;
            }
            return ok;
        }
        catch (FormatException)
        {
            return false;
        }
    }

    private static string ComputeEnvFingerprint(string envPassword, byte[] secret)
    {
        var mac = ComputeHmac($"env_pwd:{envPassword}", secret);
        return Convert.ToHexString(mac).ToLowerInvariant();
    }

    private static string NextGeneration(string currentGen)
    {
        if (long.TryParse(currentGen, NumberStyles.None, CultureInfo.InvariantCulture, out var num))
        {
            return (num + 1).ToString(CultureInfo.InvariantCulture);
        }
        return DateTimeOffset.UtcNow.ToUnixTimeSeconds().ToString(CultureInfo.InvariantCulture);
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

    private void PruneStaleRateLimitBucketsLocked(DateTimeOffset cutoff)
    {
        var toRemove = new List<string>();
        foreach (var kvp in _failedAttemptsByIp)
        {
            kvp.Value.RemoveAll(t => t <= cutoff);
            if (kvp.Value.Count == 0)
            {
                toRemove.Add(kvp.Key);
            }
        }
        foreach (var key in toRemove)
        {
            _failedAttemptsByIp.Remove(key);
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
