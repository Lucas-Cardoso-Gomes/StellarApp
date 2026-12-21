using System.Security.Cryptography;
using System.Text;

namespace AstroObservatory.Services;

/// <summary>
/// Shared secret used by the Python engine on <c>/api/internal/*</c> webhooks (contract §1).
/// Resolution order: env ASTRO_INTERNAL_TOKEN → data/.internal_token → freshly generated (written to the file).
/// </summary>
public sealed class InternalTokenService
{
    public const string HeaderName = "X-Astro-Internal-Token";

    private readonly byte[] _tokenBytes;

    public InternalTokenService(AppPaths paths, ILogger<InternalTokenService> logger)
    {
        var token = Environment.GetEnvironmentVariable("ASTRO_INTERNAL_TOKEN")?.Trim();
        if (string.IsNullOrEmpty(token))
        {
            try
            {
                if (File.Exists(paths.InternalTokenPath))
                    token = File.ReadAllText(paths.InternalTokenPath).Trim();
            }
            catch (Exception ex)
            {
                logger.LogWarning(ex, "Could not read internal token file {Path}", paths.InternalTokenPath);
            }

            if (string.IsNullOrEmpty(token))
            {
                token = Convert.ToHexString(RandomNumberGenerator.GetBytes(32)).ToLowerInvariant();
                try
                {
                    File.WriteAllText(paths.InternalTokenPath, token);
                }
                catch (Exception ex)
                {
                    logger.LogError(ex, "Could not persist internal token to {Path}; Python webhooks will fall back to SQLite.", paths.InternalTokenPath);
                }
            }
        }

        _tokenBytes = Encoding.UTF8.GetBytes(token);
    }

    public bool IsValid(string? providedToken)
    {
        if (string.IsNullOrEmpty(providedToken)) return false;
        var provided = Encoding.UTF8.GetBytes(providedToken.Trim());
        return CryptographicOperations.FixedTimeEquals(provided, _tokenBytes);
    }

    public bool IsValidRequest(HttpContext ctx) =>
        ctx.Request.Headers.TryGetValue(HeaderName, out var values) && IsValid(values.ToString());
}
