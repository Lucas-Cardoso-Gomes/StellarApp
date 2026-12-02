using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text.Json;
using AstroObservatory.Data;
using AstroObservatory.Models;
using AstroObservatory.Services;
using Microsoft.AspNetCore.Http.Features;
using Microsoft.AspNetCore.StaticFiles;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.FileProviders;

var builder = WebApplication.CreateBuilder(args);

var repoRoot = Path.GetFullPath(Path.Combine(builder.Environment.ContentRootPath, ".."));
var dataDir = Environment.GetEnvironmentVariable("ASTRO_DATA_DIR") ?? Path.Combine(repoRoot, "data");
var capturesDir = Path.Combine(dataDir, "captures");
var solvedDir = Path.Combine(dataDir, "solved");
var mosaicTilesDir = Path.Combine(dataDir, "mosaic_tiles");
var mosaicMetaPath = Path.Combine(dataDir, "mosaic_state", "mosaic_meta.json");
var deepSkyJsonPath = Path.Combine(dataDir, "deep_sky_catalog.json");
var dbPath = Path.Combine(dataDir, "observatory.db");

Directory.CreateDirectory(dataDir);
Directory.CreateDirectory(capturesDir);
Directory.CreateDirectory(solvedDir);
Directory.CreateDirectory(mosaicTilesDir);

builder.WebHost.ConfigureKestrel(options =>
{
    options.Limits.MaxRequestBodySize = 512L * 1024 * 1024;
});

builder.Services.Configure<FormOptions>(options =>
{
    options.MultipartBodyLengthLimit = 512L * 1024 * 1024;
});

builder.Services.AddDbContext<ObservatoryDbContext>(options =>
    options.UseSqlite($"Data Source={dbPath}"));

var pythonBaseUrl = Environment.GetEnvironmentVariable("ASTRO_PYTHON_URL") ?? "http://127.0.0.1:8001";
builder.Services.AddHttpClient<PythonEngineClient>(client =>
{
    client.BaseAddress = new Uri(pythonBaseUrl);
    client.Timeout = TimeSpan.FromSeconds(15);
});

builder.Services.AddSingleton(new BlankTileProvider(mosaicTilesDir));
builder.Services.AddCors(o => o.AddDefaultPolicy(p => p.AllowAnyOrigin().AllowAnyHeader().AllowAnyMethod()));

var app = builder.Build();
app.UseCors();

// Initialize SQLite with WAL mode so Python worker & ASP.NET Core can read/write safely
using (var scope = app.Services.CreateScope())
{
    var db = scope.ServiceProvider.GetRequiredService<ObservatoryDbContext>();
    db.Database.EnsureCreated();
    db.Database.ExecuteSqlRaw("PRAGMA journal_mode=WAL;");
}

// Serve static web UI (offline OpenSeadragon + Observatory interface)
app.UseDefaultFiles();
app.UseStaticFiles();

var contentTypeProvider = new FileExtensionContentTypeProvider();
contentTypeProvider.Mappings[".tiff"] = "image/tiff";
contentTypeProvider.Mappings[".tif"] = "image/tiff";
contentTypeProvider.Mappings[".dzi"] = "application/xml";

app.UseStaticFiles(new StaticFileOptions
{
    FileProvider = new PhysicalFileProvider(capturesDir),
    RequestPath = "/captures",
    ContentTypeProvider = contentTypeProvider
});

app.UseStaticFiles(new StaticFileOptions
{
    FileProvider = new PhysicalFileProvider(solvedDir),
    RequestPath = "/solved",
    ContentTypeProvider = contentTypeProvider
});

static List<string> GetLocalLanUrls(int port)
{
    var urls = new List<string>();
    try
    {
        foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.OperationalStatus != OperationalStatus.Up ||
                ni.NetworkInterfaceType == NetworkInterfaceType.Loopback)
                continue;

            foreach (var ua in ni.GetIPProperties().UnicastAddresses)
            {
                if (ua.Address.AddressFamily == AddressFamily.InterNetwork &&
                    !IPAddress.IsLoopback(ua.Address))
                {
                    urls.Add($"http://{ua.Address}:{port}");
                }
            }
        }
    }
    catch
    {
        // Ignore network enumeration issues
    }
    return urls.Distinct().ToList();
}

static void PopulateTelemetryFields(CaptureRecord record, string telemetryRawJson)
{
    using var doc = JsonDocument.Parse(telemetryRawJson);
    var root = doc.RootElement;

    if (root.TryGetProperty("capture_id", out var cidProp) &&
        !string.IsNullOrWhiteSpace(cidProp.GetString()))
    {
        record.CaptureId = cidProp.GetString()!.Trim();
    }
    if (root.TryGetProperty("timestamp_utc", out var tsProp))
    {
        record.TimestampUtc = tsProp.GetString();
    }
    if (root.TryGetProperty("device", out var devProp) && devProp.ValueKind == JsonValueKind.Object)
    {
        var mfg = devProp.TryGetProperty("manufacturer", out var m) ? m.GetString() : "";
        var mdl = devProp.TryGetProperty("model", out var md) ? md.GetString() : "";
        record.DeviceModel = $"{mfg} {mdl}".Trim();
    }
    if (root.TryGetProperty("location", out var locProp) && locProp.ValueKind == JsonValueKind.Object)
    {
        if (locProp.TryGetProperty("latitude", out var lat)) record.Latitude = lat.GetDouble();
        if (locProp.TryGetProperty("longitude", out var lon)) record.Longitude = lon.GetDouble();
        if (locProp.TryGetProperty("altitude_m", out var altM)) record.AltitudeM = altM.GetDouble();
    }
    if (root.TryGetProperty("pointing", out var ptProp) && ptProp.ValueKind == JsonValueKind.Object)
    {
        if (ptProp.TryGetProperty("azimuth_true_deg", out var az)) record.AzimuthTrueDeg = az.GetDouble();
        if (ptProp.TryGetProperty("altitude_deg", out var alt)) record.AltitudeDeg = alt.GetDouble();
        if (ptProp.TryGetProperty("roll_deg", out var roll)) record.RollDeg = roll.GetDouble();
    }
    if (root.TryGetProperty("optics", out var optProp) && optProp.ValueKind == JsonValueKind.Object)
    {
        if (optProp.TryGetProperty("fov_horizontal_deg", out var fh)) record.FovHorizontalDeg = fh.GetDouble();
        if (optProp.TryGetProperty("fov_vertical_deg", out var fv)) record.FovVerticalDeg = fv.GetDouble();
    }
    if (root.TryGetProperty("stack_info", out var stProp) && stProp.ValueKind == JsonValueKind.Object)
    {
        if (stProp.TryGetProperty("frame_count", out var fc)) record.FrameCount = fc.GetInt32();
        if (stProp.TryGetProperty("single_exposure_sec", out var se)) record.SingleExposureSec = se.GetDouble();
        if (stProp.TryGetProperty("total_integration_sec", out var ti)) record.TotalIntegrationSec = ti.GetDouble();
        if (stProp.TryGetProperty("iso", out var iso)) record.Iso = iso.GetInt32();
    }
}

// --- API Endpoints ---

app.MapGet("/api/health", async (PythonEngineClient py) =>
{
    var pyHealthy = await py.IsHealthyAsync();
    return Results.Ok(new
    {
        status = "ok",
        pythonEngineOnline = pyHealthy,
        localLanUrls = GetLocalLanUrls(5000),
        timestampUtc = DateTime.UtcNow.ToString("O")
    });
});

app.MapPost("/api/captures/upload", async (
    HttpRequest request,
    ObservatoryDbContext db,
    PythonEngineClient pyClient) =>
{
    if (!request.HasFormContentType)
        return Results.BadRequest(new { error = "Expected multipart/form-data" });

    var form = await request.ReadFormAsync();
    var tiffFormFile = form.Files.GetFile("stacked_linear.tiff")
        ?? form.Files.GetFile("image")
        ?? form.Files.FirstOrDefault(f =>
            f.FileName.EndsWith(".tiff", StringComparison.OrdinalIgnoreCase) ||
            f.FileName.EndsWith(".tif", StringComparison.OrdinalIgnoreCase) ||
            f.FileName.EndsWith(".png", StringComparison.OrdinalIgnoreCase) ||
            (f.Name != "preview_stretched.jpg" && f.Name != "telemetry.json" &&
             (f.FileName.EndsWith(".jpg", StringComparison.OrdinalIgnoreCase) ||
              f.FileName.EndsWith(".jpeg", StringComparison.OrdinalIgnoreCase))));

    if (tiffFormFile is null || tiffFormFile.Length == 0)
        return Results.BadRequest(new { error = "Missing science image file (stacked_linear.tiff or image)." });

    var captureId = Guid.NewGuid().ToString();
    string? telemetryRaw = null;
    var telemetryFile = form.Files.GetFile("telemetry.json");
    if (telemetryFile is not null && telemetryFile.Length > 0)
    {
        using var sr = new StreamReader(telemetryFile.OpenReadStream());
        telemetryRaw = await sr.ReadToEndAsync();
    }
    else if (form.TryGetValue("telemetry", out var telField) && !string.IsNullOrWhiteSpace(telField))
    {
        telemetryRaw = telField.ToString();
    }

    var record = new CaptureRecord
    {
        CaptureId = captureId,
        CreatedUtc = DateTime.UtcNow,
        Status = "PENDING",
        HasTelemetry = !string.IsNullOrWhiteSpace(telemetryRaw),
        TelemetryJson = telemetryRaw,
        IsBlindSolve = string.IsNullOrWhiteSpace(telemetryRaw),
        TotalIntegrationSec = 60.0
    };

    if (!string.IsNullOrWhiteSpace(telemetryRaw))
    {
        try
        {
            PopulateTelemetryFields(record, telemetryRaw);
        }
        catch (Exception ex)
        {
            return Results.BadRequest(new { error = $"Invalid telemetry.json: {ex.Message}" });
        }
    }

    // Ensure unique folder even if client resends same capture_id
    if (await db.Captures.AnyAsync(c => c.CaptureId == record.CaptureId))
    {
        record.CaptureId = Guid.NewGuid().ToString();
    }

    var capDir = Path.Combine(capturesDir, record.CaptureId);
    Directory.CreateDirectory(capDir);

    var ext = Path.GetExtension(tiffFormFile.FileName);
    if (string.IsNullOrWhiteSpace(ext)) ext = ".tiff";
    var savedImageName = tiffFormFile.Name == "stacked_linear.tiff" || ext.Contains("tif", StringComparison.OrdinalIgnoreCase)
        ? "stacked_linear.tiff"
        : $"input{ext.ToLowerInvariant()}";
    record.ImageFileName = savedImageName;

    var imgDestPath = Path.Combine(capDir, savedImageName);
    await using (var fs = File.Create(imgDestPath))
    {
        await tiffFormFile.CopyToAsync(fs);
    }

    var previewFormFile = form.Files.GetFile("preview_stretched.jpg");
    if (previewFormFile is not null && previewFormFile.Length > 0)
    {
        record.PreviewFileName = "preview_stretched.jpg";
        var prevPath = Path.Combine(capDir, "preview_stretched.jpg");
        await using var fsPrev = File.Create(prevPath);
        await previewFormFile.CopyToAsync(fsPrev);
    }

    if (!string.IsNullOrWhiteSpace(telemetryRaw))
    {
        await File.WriteAllTextAsync(Path.Combine(capDir, "telemetry.json"), telemetryRaw);
    }

    db.Captures.Add(record);
    await db.SaveChangesAsync();

    var queued = await pyClient.EnqueueCaptureAsync(record.CaptureId);
    if (!queued)
    {
        record.ErrorMessage = "Aguardando motor científico Python (http://127.0.0.1:8001).";
        await db.SaveChangesAsync();
    }

    return Results.Accepted($"/api/captures/{record.CaptureId}", new
    {
        capture_id = record.CaptureId,
        status = record.Status,
        has_telemetry = record.HasTelemetry,
        queued_to_engine = queued
    });
});

app.MapGet("/api/captures", async (ObservatoryDbContext db) =>
{
    var list = await db.Captures
        .OrderByDescending(c => c.CreatedUtc)
        .Select(c => new
        {
            c.CaptureId,
            c.CreatedUtc,
            c.Status,
            c.ErrorMessage,
            c.IsBlindSolve,
            c.SolveMode,
            c.ImageFileName,
            c.PreviewFileName,
            c.HasTelemetry,
            c.TimestampUtc,
            c.DeviceModel,
            c.FrameCount,
            c.SingleExposureSec,
            c.TotalIntegrationSec,
            c.Iso,
            c.SolvedRaDeg,
            c.SolvedDecDeg,
            c.SolvedFovHorizontalDeg,
            c.SolvedFovVerticalDeg,
            c.SolvedRotationDeg,
            c.RmsErrorArcsec,
            c.MatchedStars,
            c.FootprintJson
        })
        .ToListAsync();
    return Results.Ok(list);
});

app.MapGet("/api/captures/{id}", async (string id, ObservatoryDbContext db) =>
{
    var cap = await db.Captures.FindAsync(id);
    return cap is null ? Results.NotFound() : Results.Ok(cap);
});

app.MapDelete("/api/captures/{id}", async (string id, ObservatoryDbContext db) =>
{
    var cap = await db.Captures.FindAsync(id);
    if (cap is null) return Results.NotFound();

    db.Captures.Remove(cap);
    await db.SaveChangesAsync();

    var dir = Path.Combine(capturesDir, id);
    if (Directory.Exists(dir)) Directory.Delete(dir, true);

    var wcsFile = Path.Combine(solvedDir, $"{id}_wcs.json");
    if (File.Exists(wcsFile)) File.Delete(wcsFile);

    return Results.Ok(new { deleted = id });
});

app.MapPost("/api/internal/captures/{id}/status", async (
    string id,
    StatusUpdateWebhookDto dto,
    ObservatoryDbContext db) =>
{
    var cap = await db.Captures.FindAsync(id);
    if (cap is null) return Results.NotFound();

    if (!string.IsNullOrWhiteSpace(dto.Status)) cap.Status = dto.Status;
    if (dto.ErrorMessage is not null) cap.ErrorMessage = dto.ErrorMessage;
    if (dto.SolveMode is not null) cap.SolveMode = dto.SolveMode;
    if (dto.IsBlindSolve.HasValue) cap.IsBlindSolve = dto.IsBlindSolve.Value;
    if (dto.SolvedRaDeg.HasValue) cap.SolvedRaDeg = dto.SolvedRaDeg;
    if (dto.SolvedDecDeg.HasValue) cap.SolvedDecDeg = dto.SolvedDecDeg;
    if (dto.SolvedFovHorizontalDeg.HasValue) cap.SolvedFovHorizontalDeg = dto.SolvedFovHorizontalDeg;
    if (dto.SolvedFovVerticalDeg.HasValue) cap.SolvedFovVerticalDeg = dto.SolvedFovVerticalDeg;
    if (dto.SolvedRotationDeg.HasValue) cap.SolvedRotationDeg = dto.SolvedRotationDeg;
    if (dto.RmsErrorArcsec.HasValue) cap.RmsErrorArcsec = dto.RmsErrorArcsec;
    if (dto.MatchedStars.HasValue) cap.MatchedStars = dto.MatchedStars;
    if (dto.FootprintJson is not null) cap.FootprintJson = dto.FootprintJson;
    if (dto.WcsJsonPath is not null) cap.WcsJsonPath = dto.WcsJsonPath;
    if (dto.PreviewFileName is not null) cap.PreviewFileName = dto.PreviewFileName;

    await db.SaveChangesAsync();
    return Results.Ok(new { updated = id, status = cap.Status });
});

app.MapGet("/api/observatory/stats", async (ObservatoryDbContext db) =>
{
    var all = await db.Captures.ToListAsync();
    var completed = all.Where(c => c.Status == "COMPLETED").ToList();
    var processing = all.Count(c =>
        c.Status is "PENDING" or "SOLVING_WCS" or "BLENDING_MOSAIC" or "GENERATING_TILES");
    var failed = all.Count(c => c.Status == "FAILED");

    double coveragePct = 0.0;
    double coverageSqDeg = 0.0;
    int activeChunks = 0;

    if (File.Exists(mosaicMetaPath))
    {
        try
        {
            using var doc = JsonDocument.Parse(await File.ReadAllTextAsync(mosaicMetaPath));
            var r = doc.RootElement;
            if (r.TryGetProperty("sky_coverage_pct", out var p)) coveragePct = p.GetDouble();
            if (r.TryGetProperty("sky_coverage_sq_deg", out var s)) coverageSqDeg = s.GetDouble();
            if (r.TryGetProperty("active_chunks", out var a)) activeChunks = a.GetInt32();
        }
        catch { }
    }

    return Results.Ok(new ObservatoryStatsDto
    {
        TotalCaptures = all.Count,
        CompletedCaptures = completed.Count,
        ProcessingCaptures = processing,
        FailedCaptures = failed,
        TotalIntegrationSec = completed.Sum(c => c.TotalIntegrationSec ?? 0.0),
        SkyCoveragePct = coveragePct,
        SkyCoverageSqDeg = coverageSqDeg,
        ActiveChunks = activeChunks,
        LocalLanUrls = GetLocalLanUrls(5000)
    });
});

app.MapGet("/api/observatory/overlays", async (ObservatoryDbContext db) =>
{
    object? catalog = null;
    if (File.Exists(deepSkyJsonPath))
    {
        catalog = JsonSerializer.Deserialize<JsonElement>(await File.ReadAllTextAsync(deepSkyJsonPath));
    }

    var footprints = await db.Captures
        .Where(c => c.Status == "COMPLETED" && c.FootprintJson != null)
        .Select(c => new
        {
            c.CaptureId,
            c.TimestampUtc,
            c.SolveMode,
            c.SolvedRaDeg,
            c.SolvedDecDeg,
            c.SolvedFovHorizontalDeg,
            c.SolvedFovVerticalDeg,
            c.RmsErrorArcsec,
            c.TotalIntegrationSec,
            c.FootprintJson
        })
        .ToListAsync();

    return Results.Ok(new { catalog, footprints });
});

app.MapPost("/api/mosaic/reprocess", async (PythonEngineClient pyClient) =>
{
    var ok = await pyClient.TriggerMosaicReprocessAsync();
    return ok ? Results.Accepted() : Results.StatusCode(503);
});

// DeepZoom manifest & seamless missing-tile dark-sky fallback (prevents 404 floods on unmapped sky)
app.MapGet("/mosaic_tiles/sky_mosaic.dzi", (HttpResponse response) =>
{
    response.Headers.CacheControl = "no-cache, no-store, must-revalidate";
    var dziPath = Path.Combine(mosaicTilesDir, "sky_mosaic.dzi");
    if (File.Exists(dziPath))
    {
        return Results.File(dziPath, "application/xml");
    }
    var fallbackXml =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
        "<Image xmlns=\"http://schemas.microsoft.com/deepzoom/2008\" Format=\"jpg\" Overlap=\"0\" TileSize=\"256\">\n" +
        "  <Size Width=\"16384\" Height=\"8192\"/>\n" +
        "</Image>\n";
    return Results.Content(fallbackXml, "application/xml");
});

app.MapGet("/mosaic_tiles/sky_mosaic_files/{level:int}/{fileName}", (
    int level,
    string fileName,
    HttpResponse response,
    BlankTileProvider blankProvider) =>
{
    response.Headers.CacheControl = "no-cache, must-revalidate";
    if (fileName.Contains("..") || fileName.Contains('/') || fileName.Contains('\\'))
        return Results.BadRequest();

    var tilePath = Path.Combine(mosaicTilesDir, "sky_mosaic_files", level.ToString(), fileName);
    if (File.Exists(tilePath))
    {
        return Results.File(tilePath, "image/jpeg");
    }
    return Results.Bytes(blankProvider.GetBlankTileBytes(), "image/jpeg");
});

app.Run();
