namespace AstroObservatory.Services;

/// <summary>Atomic per-IP rate limiter for unauthenticated LAN uploads (e.g., Android AstroStacker).</summary>
public sealed class UploadRateLimiter
{
    private const int MaxUploadsPerWindow = 30;
    private static readonly TimeSpan Window = TimeSpan.FromMinutes(5);

    private readonly object _lock = new();
    private readonly Dictionary<string, List<DateTimeOffset>> _buckets = new(StringComparer.Ordinal);

    public bool TryAcquire(HttpContext ctx)
    {
        var key = AdminAuthService.GetClientIpKey(ctx);
        var now = DateTimeOffset.UtcNow;
        var cutoff = now - Window;

        lock (_lock)
        {
            if (!_buckets.TryGetValue(key, out var list))
            {
                list = new List<DateTimeOffset>();
                _buckets[key] = list;
            }

            list.RemoveAll(t => t <= cutoff);
            if (list.Count >= MaxUploadsPerWindow)
            {
                return false;
            }

            list.Add(now);

            if (_buckets.Count > 512)
            {
                var empty = new List<string>();
                foreach (var kv in _buckets)
                {
                    kv.Value.RemoveAll(t => t <= cutoff);
                    if (kv.Value.Count == 0) empty.Add(kv.Key);
                }
                foreach (var k in empty) _buckets.Remove(k);
            }

            return true;
        }
    }
}
