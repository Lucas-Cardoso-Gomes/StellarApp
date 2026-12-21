using System.Collections.Concurrent;
using System.Text;
using System.Text.Json;
using Microsoft.Data.Sqlite;

namespace AstroObservatory.Services;

public sealed record StarCatalogItemDto(double Ra, double Dec, double Mag, string? Name, double? Bv);

public sealed record ConstellationCenter(string Abbr, string Name, double RaDeg, double DecDeg);

public sealed record DeepSkySnapshot(
    long FileTicks,
    byte[] RawJsonBytes,
    JsonElement? ParsedElement,
    IReadOnlyList<ConstellationCenter> Constellations);

/// <summary>
/// Caches <c>deep_sky_catalog.json</c> by file mtime and serves cached queries against
/// <c>star_catalog.db</c> (SQLite read-only) for <c>/api/catalog/*</c> and <c>/api/stats/timeline</c>.
/// </summary>
public sealed class CatalogService
{
    private static readonly byte[] EmptyDeepSkyBytes = Encoding.UTF8.GetBytes("{\"constellations\":[],\"objects\":[]}");

    private readonly AppPaths _paths;
    private readonly ILogger<CatalogService> _logger;

    private readonly object _deepSkyLock = new();
    private DeepSkySnapshot _deepSky = new(long.MinValue, EmptyDeepSkyBytes, null, Array.Empty<ConstellationCenter>());

    private long _starsDbTicks = long.MinValue;
    private readonly ConcurrentDictionary<int, IReadOnlyList<StarCatalogItemDto>> _starsCache = new();
    private readonly object _starsLock = new();

    public CatalogService(AppPaths paths, ILogger<CatalogService> logger)
    {
        _paths = paths;
        _logger = logger;
    }

    public DeepSkySnapshot GetDeepSkySnapshot()
    {
        lock (_deepSkyLock)
        {
            var path = _paths.DeepSkyJsonPath;
            var fi = new FileInfo(path);
            if (!fi.Exists)
            {
                if (_deepSky.FileTicks != -1L)
                {
                    _deepSky = new DeepSkySnapshot(-1L, EmptyDeepSkyBytes, null, Array.Empty<ConstellationCenter>());
                }
                return _deepSky;
            }

            long ticks = fi.LastWriteTimeUtc.Ticks;
            if (ticks == _deepSky.FileTicks)
            {
                return _deepSky;
            }

            try
            {
                byte[] bytes;
                using (var fs = SharedFileIO.OpenSharedRead(path))
                using (var ms = new MemoryStream((int)Math.Min(fs.Length, 16 * 1024 * 1024)))
                {
                    fs.CopyTo(ms);
                    bytes = ms.ToArray();
                }

                var parsed = JsonSerializer.Deserialize<JsonElement>(bytes);
                var constellations = ParseConstellations(parsed);
                _deepSky = new DeepSkySnapshot(ticks, bytes, parsed, constellations);
            }
            catch (Exception ex)
            {
                _logger.LogWarning(ex, "Failed to read deep_sky_catalog.json from {Path}", path);
            }

            return _deepSky;
        }
    }

    public (bool Exists, IReadOnlyList<StarCatalogItemDto> Stars) GetStars(double magLimit)
    {
        var clamped = Math.Clamp(double.IsFinite(magLimit) ? magLimit : 5.5, -2.0, 12.0);
        int bucketKey = (int)Math.Round(clamped * 100.0);
        double effectiveMag = bucketKey / 100.0;

        var dbPath = _paths.StarCatalogPath;
        var fi = new FileInfo(dbPath);
        if (!fi.Exists)
        {
            return (false, Array.Empty<StarCatalogItemDto>());
        }

        long ticks = fi.LastWriteTimeUtc.Ticks;
        if (ticks != Volatile.Read(ref _starsDbTicks))
        {
            lock (_starsLock)
            {
                if (ticks != _starsDbTicks)
                {
                    _starsCache.Clear();
                    Volatile.Write(ref _starsDbTicks, ticks);
                }
            }
        }

        if (_starsCache.TryGetValue(bucketKey, out var cached))
        {
            return (true, cached);
        }

        var list = QueryStarsFromSqlite(dbPath, effectiveMag);
        if (_starsCache.Count > 64)
        {
            _starsCache.Clear();
        }
        _starsCache[bucketKey] = list;
        return (true, list);
    }

    private IReadOnlyList<StarCatalogItemDto> QueryStarsFromSqlite(string dbPath, double magLimit)
    {
        var result = new List<StarCatalogItemDto>();
        try
        {
            var cs = new SqliteConnectionStringBuilder
            {
                DataSource = dbPath,
                Mode = SqliteOpenMode.ReadOnly,
                Cache = SqliteCacheMode.Shared
            }.ToString();

            using var conn = new SqliteConnection(cs);
            conn.Open();

            using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT ra_deg, dec_deg, vmag, name, bv
                FROM stars
                WHERE vmag <= $mag
                ORDER BY vmag ASC
                """;
            cmd.Parameters.AddWithValue("$mag", magLimit);

            using var reader = cmd.ExecuteReader();
            while (reader.Read())
            {
                double ra = reader.GetDouble(0);
                double dec = reader.GetDouble(1);
                double mag = reader.GetDouble(2);
                string? name = reader.IsDBNull(3) ? null : reader.GetString(3);
                if (string.IsNullOrWhiteSpace(name)) name = null;
                double? bv = reader.IsDBNull(4) ? null : reader.GetDouble(4);
                if (bv.HasValue && !double.IsFinite(bv.Value)) bv = null;

                result.Add(new StarCatalogItemDto(
                    Math.Round(ra, 5),
                    Math.Round(dec, 5),
                    Math.Round(mag, 3),
                    name,
                    bv.HasValue ? Math.Round(bv.Value, 3) : null));
            }
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to query star_catalog.db at {Path}", dbPath);
        }

        return result;
    }

    private static IReadOnlyList<ConstellationCenter> ParseConstellations(JsonElement root)
    {
        var list = new List<ConstellationCenter>();
        if (root.ValueKind != JsonValueKind.Object ||
            !root.TryGetProperty("constellations", out var arr) ||
            arr.ValueKind != JsonValueKind.Array)
        {
            return list;
        }

        foreach (var item in arr.EnumerateArray())
        {
            if (item.ValueKind != JsonValueKind.Object) continue;
            var abbr = item.TryGetProperty("abbr", out var a) && a.ValueKind == JsonValueKind.String ? a.GetString() : null;
            var name = item.TryGetProperty("name", out var n) && n.ValueKind == JsonValueKind.String ? n.GetString() : abbr;
            if (string.IsNullOrWhiteSpace(name)) continue;

            if (item.TryGetProperty("center", out var c) &&
                c.ValueKind == JsonValueKind.Array &&
                c.GetArrayLength() >= 2 &&
                c[0].TryGetDouble(out var ra) &&
                c[1].TryGetDouble(out var dec) &&
                double.IsFinite(ra) &&
                double.IsFinite(dec))
            {
                list.Add(new ConstellationCenter(abbr ?? name, name!, ra, dec));
            }
        }
        return list;
    }
}
