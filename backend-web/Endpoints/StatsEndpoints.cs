using System.Data;
using AstroObservatory.Data;
using AstroObservatory.Models;
using AstroObservatory.Services;
using Microsoft.EntityFrameworkCore;

namespace AstroObservatory.Endpoints;

public static class StatsEndpoints
{
    public static void MapStatsEndpoints(this IEndpointRouteBuilder app)
    {
        // Contract §5: cheap polling endpoint, NO Python call
        app.MapGet("/api/version", (VersionTracker versions) =>
        {
            return Results.Ok(new
            {
                capturesVersion = versions.CapturesVersion,
                mosaicVersion = versions.GetMosaicVersion(),
                engineBusy = versions.EngineBusy
            });
        });

        app.MapGet("/api/health", async (
            HttpContext ctx,
            AdminAuthService auth,
            PythonEngineClient py,
            NetworkInfoService netInfo,
            WebHostInfo hostInfo,
            CancellationToken ct) =>
        {
            if (!auth.IsAdmin(ctx))
            {
                return Results.Ok(new
                {
                    status = "ok",
                    timestampUtc = DateTime.UtcNow.ToString("O")
                });
            }

            var (pyHealthy, _, _, _, hw, reprocessStatus) = await py.GetEngineStatusWithHardwareAsync(ct);
            return Results.Ok(new
            {
                status = "ok",
                https = hostInfo.HttpsEnabled,
                pythonEngineOnline = pyHealthy,
                hardware = hw,
                reprocessStatus,
                localLanUrls = netInfo.GetLocalLanUrls(),
                timestampUtc = DateTime.UtcNow.ToString("O")
            });
        });

        var obsGroup = app.MapGroup("/api/observatory");

        obsGroup.MapGet("/stats", async (
            HttpContext ctx,
            ObservatoryDbContext db,
            PythonEngineClient pyClient,
            AdminAuthService auth,
            VersionTracker versions,
            NetworkInfoService netInfo,
            CancellationToken ct) =>
        {
            bool isAdmin = auth.IsAdmin(ctx);
            var mosaicMeta = versions.GetMosaicMeta();

            var conn = db.Database.GetDbConnection();
            if (conn.State != ConnectionState.Open)
                await conn.OpenAsync(ct);

            if (!isAdmin)
            {
                int completedCount = 0;
                double totalIntegration = 0.0;
                int withExposure = 0;

                await using (var cmd = conn.CreateCommand())
                {
                    cmd.CommandText = """
                        SELECT
                            COUNT(*),
                            COALESCE(SUM(CASE WHEN TotalIntegrationSec > 0 THEN TotalIntegrationSec ELSE 0.0 END), 0.0),
                            COALESCE(SUM(CASE WHEN TotalIntegrationSec > 0 THEN 1 ELSE 0 END), 0)
                        FROM Captures
                        WHERE Status = 'COMPLETED' AND IsVisible = 1
                        """;
                    await using var reader = await cmd.ExecuteReaderAsync(ct);
                    if (await reader.ReadAsync(ct))
                    {
                        completedCount = reader.IsDBNull(0) ? 0 : reader.GetInt32(0);
                        totalIntegration = reader.IsDBNull(1) ? 0.0 : reader.GetDouble(1);
                        withExposure = reader.IsDBNull(2) ? 0 : reader.GetInt32(2);
                    }
                }

                return Results.Ok(new ObservatoryStatsDto
                {
                    TotalCaptures = completedCount,
                    CompletedCaptures = completedCount,
                    ProcessingCaptures = 0,
                    FailedCaptures = 0,
                    TotalIntegrationSec = double.IsFinite(totalIntegration) ? totalIntegration : 0.0,
                    WithExposureCaptures = withExposure,
                    MissingExposureCaptures = 0,
                    SkyCoveragePct = mosaicMeta.SkyCoveragePct,
                    SkyCoverageSqDeg = mosaicMeta.SkyCoverageSqDeg,
                    ActiveChunks = mosaicMeta.ActiveChunks,
                    MosaicVersion = mosaicMeta.MosaicVersion,
                    PythonEngineOnline = true,
                    EngineBusy = false,
                    ActiveJob = null,
                    Hardware = null,
                    ReprocessStatus = null,
                    LocalLanUrls = new List<string>()
                });
            }

            int total = 0, completed = 0, processing = 0, failed = 0, adminWithExp = 0, adminMissingExp = 0;
            double adminIntegration = 0.0;

            await using (var cmd = conn.CreateCommand())
            {
                cmd.CommandText = """
                    SELECT
                        COUNT(*),
                        COALESCE(SUM(CASE WHEN Status = 'COMPLETED' THEN 1 ELSE 0 END), 0),
                        COALESCE(SUM(CASE WHEN Status IN ('PENDING','SOLVING_WCS','BLENDING_MOSAIC','GENERATING_TILES') THEN 1 ELSE 0 END), 0),
                        COALESCE(SUM(CASE WHEN Status = 'FAILED' THEN 1 ELSE 0 END), 0),
                        COALESCE(SUM(CASE WHEN Status = 'COMPLETED' AND TotalIntegrationSec > 0 THEN TotalIntegrationSec ELSE 0.0 END), 0.0),
                        COALESCE(SUM(CASE WHEN Status = 'COMPLETED' AND TotalIntegrationSec > 0 THEN 1 ELSE 0 END), 0),
                        COALESCE(SUM(CASE WHEN Status = 'COMPLETED' AND (TotalIntegrationSec IS NULL OR TotalIntegrationSec <= 0) THEN 1 ELSE 0 END), 0)
                    FROM Captures
                    """;
                await using var reader = await cmd.ExecuteReaderAsync(ct);
                if (await reader.ReadAsync(ct))
                {
                    total = reader.IsDBNull(0) ? 0 : reader.GetInt32(0);
                    completed = reader.IsDBNull(1) ? 0 : reader.GetInt32(1);
                    processing = reader.IsDBNull(2) ? 0 : reader.GetInt32(2);
                    failed = reader.IsDBNull(3) ? 0 : reader.GetInt32(3);
                    adminIntegration = reader.IsDBNull(4) ? 0.0 : reader.GetDouble(4);
                    adminWithExp = reader.IsDBNull(5) ? 0 : reader.GetInt32(5);
                    adminMissingExp = reader.IsDBNull(6) ? 0 : reader.GetInt32(6);
                }
            }

            var (pyOnline, engineBusy, activeJob, _, hwStatus, reprocessStatus) =
                await pyClient.GetEngineStatusWithHardwareAsync(ct);

            return Results.Ok(new ObservatoryStatsDto
            {
                TotalCaptures = total,
                CompletedCaptures = completed,
                ProcessingCaptures = processing,
                FailedCaptures = failed,
                TotalIntegrationSec = double.IsFinite(adminIntegration) ? adminIntegration : 0.0,
                WithExposureCaptures = adminWithExp,
                MissingExposureCaptures = adminMissingExp,
                SkyCoveragePct = mosaicMeta.SkyCoveragePct,
                SkyCoverageSqDeg = mosaicMeta.SkyCoverageSqDeg,
                ActiveChunks = mosaicMeta.ActiveChunks,
                MosaicVersion = mosaicMeta.MosaicVersion,
                PythonEngineOnline = pyOnline,
                EngineBusy = engineBusy,
                ActiveJob = activeJob,
                Hardware = hwStatus,
                ReprocessStatus = reprocessStatus,
                LocalLanUrls = netInfo.GetLocalLanUrls()
            });
        });

        obsGroup.MapGet("/overlays", async (
            HttpContext ctx,
            ObservatoryDbContext db,
            AdminAuthService auth,
            CatalogService catalogs,
            AppPaths paths,
            CancellationToken ct) =>
        {
            bool isAdmin = auth.IsAdmin(ctx);
            object? catalog = catalogs.GetDeepSkySnapshot().ParsedElement;

            var footprints = isAdmin
                ? await db.Captures
                    .AsNoTracking()
                    .Where(c => c.Status == "COMPLETED" && c.FootprintJson != null)
                    .OrderBy(c => c.LayerOrder)
                    .ThenBy(c => c.CreatedUtc)
                    .Select(c => new
                    {
                        c.CaptureId,
                        c.ImageFileName,
                        c.PreviewFileName,
                        c.TimestampUtc,
                        c.SolveMode,
                        c.SolvedRaDeg,
                        c.SolvedDecDeg,
                        c.SolvedFovHorizontalDeg,
                        c.SolvedFovVerticalDeg,
                        c.RmsErrorArcsec,
                        c.TotalIntegrationSec,
                        c.FootprintJson,
                        c.LayerOrder,
                        c.Opacity,
                        c.IsVisible,
                        c.FeatherPct
                    })
                    .ToListAsync(ct)
                : await db.Captures
                    .AsNoTracking()
                    .Where(c => c.Status == "COMPLETED" && c.IsVisible && c.FootprintJson != null)
                    .OrderBy(c => c.CreatedUtc)
                    .Select(c => new
                    {
                        c.CaptureId,
                        c.ImageFileName,
                        c.PreviewFileName,
                        c.TimestampUtc,
                        c.SolveMode,
                        c.SolvedRaDeg,
                        c.SolvedDecDeg,
                        c.SolvedFovHorizontalDeg,
                        c.SolvedFovVerticalDeg,
                        c.RmsErrorArcsec,
                        c.TotalIntegrationSec,
                        c.FootprintJson,
                        LayerOrder = 0,
                        Opacity = 1.0,
                        IsVisible = true,
                        FeatherPct = 8.0
                    })
                    .ToListAsync(ct);

            var activeChunks = new List<int[]>();
            if (Directory.Exists(paths.MosaicChunksDir))
            {
                foreach (var file in Directory.EnumerateFiles(paths.MosaicChunksDir, "stretched_*_*.png"))
                {
                    var stem = Path.GetFileNameWithoutExtension(file);
                    var parts = stem.Split('_');
                    if (parts.Length == 3 && int.TryParse(parts[1], out int cx) && int.TryParse(parts[2], out int cy))
                    {
                        activeChunks.Add(new[] { cx, cy });
                    }
                }
            }

            return Results.Ok(new { catalog, footprints, activeChunks });
        });

        // Contract §5: GET /api/coverage/grid?raCells=72&decCells=36
        app.MapGet("/api/coverage/grid", async (
            int? raCells,
            int? decCells,
            ObservatoryDbContext db,
            CoverageGridService gridService,
            CancellationToken ct) =>
        {
            var result = await gridService.GetGridAsync(db, raCells ?? 72, decCells ?? 36, ct);
            return Results.Ok(new
            {
                raCells = result.RaCells,
                decCells = result.DecCells,
                cells = result.Cells
            });
        });

        // Contract §5: GET /api/stats/timeline (SQL aggregation)
        app.MapGet("/api/stats/timeline", async (
            ObservatoryDbContext db,
            CatalogService catalogs,
            CancellationToken ct) =>
        {
            var conn = db.Database.GetDbConnection();
            if (conn.State != ConnectionState.Open)
                await conn.OpenAsync(ct);

            // 1. Nights + cumulative coverageOverTime via SQL aggregation
            var nights = new List<(string Date, int Captures, double IntegrationSec)>();
            await using (var cmd = conn.CreateCommand())
            {
                cmd.CommandText = """
                    SELECT
                        substr(COALESCE(NULLIF(trim(TimestampUtc), ''), CreatedUtc), 1, 10) AS CaptureDate,
                        COUNT(*) AS CaptureCount,
                        COALESCE(SUM(CASE WHEN TotalIntegrationSec > 0 THEN TotalIntegrationSec ELSE 0.0 END), 0.0) AS IntegrationSec
                    FROM Captures
                    WHERE Status = 'COMPLETED' AND IsVisible = 1
                    GROUP BY CaptureDate
                    ORDER BY CaptureDate ASC
                    """;
                await using var reader = await cmd.ExecuteReaderAsync(ct);
                while (await reader.ReadAsync(ct))
                {
                    var dateStr = reader.IsDBNull(0) ? "0000-00-00" : reader.GetString(0).Replace(':', '-');
                    int cnt = reader.IsDBNull(1) ? 0 : reader.GetInt32(1);
                    double sec = reader.IsDBNull(2) ? 0.0 : reader.GetDouble(2);
                    if (!double.IsFinite(sec)) sec = 0.0;
                    nights.Add((dateStr, cnt, Math.Round(sec, 2)));
                }
            }

            var coverageOverTime = new List<object>(nights.Count);
            int cumCaps = 0;
            double cumSec = 0.0;
            foreach (var n in nights)
            {
                cumCaps += n.Captures;
                cumSec += n.IntegrationSec;
                coverageOverTime.Add(new
                {
                    date = n.Date,
                    cumulativeCaptures = cumCaps,
                    cumulativeIntegrationSec = Math.Round(cumSec, 2)
                });
            }

            // 2. By device via SQL aggregation
            var byDevice = new List<object>();
            await using (var cmd = conn.CreateCommand())
            {
                cmd.CommandText = """
                    SELECT
                        COALESCE(NULLIF(trim(DeviceModel), ''), 'Desconhecido') AS Device,
                        COUNT(*) AS CaptureCount,
                        COALESCE(SUM(CASE WHEN TotalIntegrationSec > 0 THEN TotalIntegrationSec ELSE 0.0 END), 0.0) AS IntegrationSec
                    FROM Captures
                    WHERE Status = 'COMPLETED' AND IsVisible = 1
                    GROUP BY Device
                    ORDER BY CaptureCount DESC, Device ASC
                    """;
                await using var reader = await cmd.ExecuteReaderAsync(ct);
                while (await reader.ReadAsync(ct))
                {
                    var dev = reader.IsDBNull(0) ? "Desconhecido" : reader.GetString(0);
                    int cnt = reader.IsDBNull(1) ? 0 : reader.GetInt32(1);
                    double sec = reader.IsDBNull(2) ? 0.0 : reader.GetDouble(2);
                    if (!double.IsFinite(sec)) sec = 0.0;
                    byDevice.Add(new { device = dev, captures = cnt, integrationSec = Math.Round(sec, 2) });
                }
            }

            // 3. By constellation (SQL projection of RA/Dec only + nearest constellation center from cached catalog)
            var constellations = catalogs.GetDeepSkySnapshot().Constellations;
            var constCounts = new Dictionary<string, int>(StringComparer.Ordinal);
            if (constellations.Count > 0)
            {
                await using var cmd = conn.CreateCommand();
                cmd.CommandText = """
                    SELECT SolvedRaDeg, SolvedDecDeg
                    FROM Captures
                    WHERE Status = 'COMPLETED' AND IsVisible = 1
                      AND SolvedRaDeg IS NOT NULL AND SolvedDecDeg IS NOT NULL
                    """;
                await using var reader = await cmd.ExecuteReaderAsync(ct);
                while (await reader.ReadAsync(ct))
                {
                    double ra = reader.GetDouble(0);
                    double dec = reader.GetDouble(1);
                    if (!double.IsFinite(ra) || !double.IsFinite(dec)) continue;

                    string? bestName = null;
                    double bestSep = double.MaxValue;
                    for (int i = 0; i < constellations.Count; i++)
                    {
                        var c = constellations[i];
                        double sep = SphericalGeometry.AngularSepDeg(ra, dec, c.RaDeg, c.DecDeg);
                        if (sep < bestSep)
                        {
                            bestSep = sep;
                            bestName = c.Name;
                        }
                    }

                    if (!string.IsNullOrWhiteSpace(bestName))
                    {
                        constCounts[bestName] = constCounts.TryGetValue(bestName, out int cur) ? cur + 1 : 1;
                    }
                }
            }

            var byConstellation = constCounts
                .OrderByDescending(kv => kv.Value)
                .ThenBy(kv => kv.Key, StringComparer.Ordinal)
                .Select(kv => new { constellation = kv.Key, captures = kv.Value })
                .ToList();

            return Results.Ok(new
            {
                nights = nights.Select(n => new { date = n.Date, captures = n.Captures, integrationSec = n.IntegrationSec }),
                byDevice,
                byConstellation,
                coverageOverTime
            });
        });
    }
}
