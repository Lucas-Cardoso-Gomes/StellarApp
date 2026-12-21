using System.Text.Json;

namespace AstroObservatory.Services;

/// <summary>Cached mosaic_meta.json snapshot.</summary>
public sealed record MosaicMetaSnapshot(double SkyCoveragePct, double SkyCoverageSqDeg, int ActiveChunks, long MosaicVersion);

/// <summary>
/// Cheap change tracking for polling clients (<c>GET /api/version</c>):
/// - capturesVersion: in-memory counter bumped on every capture insert/update/delete/status/layer change;
/// - mosaicVersion: read from mosaic_meta.json (cached by file mtime, re-checked at most once per second);
/// - engine status: last snapshot observed from the Python engine (no Python call on read).
/// </summary>
public sealed class VersionTracker
{
    private readonly string _mosaicMetaPath;
    private long _capturesVersion;

    private readonly object _metaLock = new();
    private long _metaCheckedAtTick = -10_000;
    private long _metaFileTicks = long.MinValue;
    private MosaicMetaSnapshot _meta = new(0, 0, 0, 0);

    private volatile bool _engineOnline;
    private volatile bool _engineBusy;
    private long _engineCheckedUnixMs;

    public VersionTracker(AppPaths paths)
    {
        _mosaicMetaPath = paths.MosaicMetaPath;
        // Seeded from wall clock so versions keep increasing across restarts (clients compare by equality).
        _capturesVersion = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    }

    public long CapturesVersion => Interlocked.Read(ref _capturesVersion);

    public long BumpCaptures()
    {
        lock (_metaLock)
        {
            _metaCheckedAtTick = -10_000;
        }
        return Interlocked.Increment(ref _capturesVersion);
    }

    public void SeedCaptures(long minimum)
    {
        long current;
        do
        {
            current = Interlocked.Read(ref _capturesVersion);
            if (minimum <= current) return;
        } while (Interlocked.CompareExchange(ref _capturesVersion, minimum, current) != current);
    }

    public bool EngineOnline => _engineOnline;
    public bool EngineBusy => _engineBusy;
    public long EngineCheckedUnixMs => Interlocked.Read(ref _engineCheckedUnixMs);

    public void UpdateEngineStatus(bool online, bool busy)
    {
        _engineOnline = online;
        _engineBusy = online && busy;
        Interlocked.Exchange(ref _engineCheckedUnixMs, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
    }

    public long GetMosaicVersion() => GetMosaicMeta().MosaicVersion;

    public MosaicMetaSnapshot GetMosaicMeta()
    {
        long now = Environment.TickCount64;
        lock (_metaLock)
        {
            if (now - _metaCheckedAtTick < 1000) return _meta;
            _metaCheckedAtTick = now;

            try
            {
                var fi = new FileInfo(_mosaicMetaPath);
                if (!fi.Exists)
                {
                    _metaFileTicks = long.MinValue;
                    _meta = new MosaicMetaSnapshot(0, 0, 0, 0);
                    return _meta;
                }

                long ticks = fi.LastWriteTimeUtc.Ticks;
                if (ticks == _metaFileTicks) return _meta;

                long version = new DateTimeOffset(fi.LastWriteTimeUtc).ToUnixTimeMilliseconds();
                double pct = 0, sqDeg = 0;
                int chunks = 0;
                using (var fs = SharedFileIO.OpenSharedRead(_mosaicMetaPath))
                using (var doc = JsonDocument.Parse(fs))
                {
                    var r = doc.RootElement;
                    if (r.TryGetProperty("sky_coverage_pct", out var p) && p.TryGetDouble(out var pv)) pct = pv;
                    if (r.TryGetProperty("sky_coverage_sq_deg", out var s) && s.TryGetDouble(out var sv)) sqDeg = sv;
                    if (r.TryGetProperty("active_chunks", out var a) && a.TryGetInt32(out var av)) chunks = av;
                    if (r.TryGetProperty("mosaic_version", out var v) && v.TryGetInt64(out var mv)) version = mv;
                }
                _meta = new MosaicMetaSnapshot(pct, sqDeg, chunks, version);
                _metaFileTicks = ticks;
            }
            catch
            {
                // File may be mid-write by the Python engine: keep last snapshot and retry next second.
            }
            return _meta;
        }
    }
}
