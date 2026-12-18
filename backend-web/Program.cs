using System.Collections.Concurrent;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography.X509Certificates;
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
var mosaicChunksDir = Path.Combine(dataDir, "mosaic_state", "chunks");
var mosaicMetaPath = Path.Combine(dataDir, "mosaic_state", "mosaic_meta.json");
var deepSkyJsonPath = Path.Combine(dataDir, "deep_sky_catalog.json");
var lunarFeaturesJsonPath = Path.Combine(dataDir, "lunar_features.json");
var planetaryFeaturesJsonPath = Path.Combine(dataDir, "planetary_features.json");
var bodiesDir = Path.Combine(dataDir, "bodies");
var dbPath = Path.Combine(dataDir, "observatory.db");

Directory.CreateDirectory(dataDir);
Directory.CreateDirectory(capturesDir);
Directory.CreateDirectory(solvedDir);
Directory.CreateDirectory(mosaicTilesDir);
Directory.CreateDirectory(bodiesDir);

var bodiesDirFull = Path.GetFullPath(bodiesDir)
    .TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar) + Path.DirectorySeparatorChar;

var capturesDirFull = Path.GetFullPath(capturesDir)
    .TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar) + Path.DirectorySeparatorChar;
var solvedDirFull = Path.GetFullPath(solvedDir)
    .TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar) + Path.DirectorySeparatorChar;

int webPort = int.TryParse(Environment.GetEnvironmentVariable("ASTRO_WEB_PORT"), out var parsedWebPort) &&
              parsedWebPort is > 0 and <= 65535
    ? parsedWebPort
    : 5000;

bool httpsEnabled = !string.Equals(
    Environment.GetEnvironmentVariable("ASTRO_DISABLE_HTTPS"),
    "1",
    StringComparison.OrdinalIgnoreCase);

string webScheme = httpsEnabled ? "https" : "http";
X509Certificate2? httpsCertificate = null;
if (httpsEnabled)
{
    var (cert, _, _) = SelfSignedCertificateService.EnsureServerCertificate(dataDir);
    httpsCertificate = cert;
}

bool hasExplicitUrls =
    !string.IsNullOrWhiteSpace(Environment.GetEnvironmentVariable("ASPNETCORE_URLS")) ||
    args.Any(a => a.StartsWith("--urls", StringComparison.OrdinalIgnoreCase));

if (!hasExplicitUrls)
{
    builder.WebHost.UseUrls($"{webScheme}://*:{webPort}");
}

var httpsRedirectPorts = HttpToHttpsRedirectConnectionMiddleware.ResolveHttpsPorts(args, webPort, httpsEnabled);

builder.WebHost.ConfigureKestrel(options =>
{
    options.Limits.MaxRequestBodySize = 512L * 1024 * 1024;
    if (httpsCertificate is not null)
    {
        options.ConfigureHttpsDefaults(httpsOptions =>
        {
            httpsOptions.ServerCertificate = httpsCertificate;
        });

        if (httpsRedirectPorts.Count > 0)
        {
            options.ConfigureEndpointDefaults(listenOptions =>
            {
                if (listenOptions.IPEndPoint is { Port: var endpointPort } &&
                    httpsRedirectPorts.Contains(endpointPort))
                {
                    listenOptions.Use(HttpToHttpsRedirectConnectionMiddleware.Wrap);
                }
            });
        }
    }
});

builder.Services.Configure<FormOptions>(options =>
{
    options.MultipartBodyLengthLimit = 512L * 1024 * 1024;
});

builder.Services.AddDbContext<ObservatoryDbContext>(options =>
    options.UseSqlite($"Data Source={dbPath}"));

var pythonBaseUrl = Environment.GetEnvironmentVariable("ASTRO_PYTHON_URL") ?? "http://127.0.0.1:8011";
builder.Services.AddHttpClient<PythonEngineClient>(client =>
{
    client.BaseAddress = new Uri(pythonBaseUrl);
    client.Timeout = TimeSpan.FromSeconds(300);
});
builder.Services.AddHostedService<PendingCaptureRecoveryService>();

builder.Services.AddSingleton<AdminAuthService>();
builder.Services.AddSingleton<DuplicateCaptureService>();
builder.Services.AddSingleton(new BlankTileProvider(mosaicTilesDir));
builder.Services.AddCors(o => o.AddDefaultPolicy(p => p.AllowAnyOrigin().AllowAnyHeader().AllowAnyMethod()));

var app = builder.Build();
app.Use(async (ctx, next) =>
{
    ctx.Response.Headers["X-Content-Type-Options"] = "nosniff";
    ctx.Response.Headers["X-Frame-Options"] = "SAMEORIGIN";
    ctx.Response.Headers["Referrer-Policy"] = "same-origin";
    await next();
});
app.UseCors();

// Initialize SQLite with WAL mode & safe idempotent schema migration for existing DBs
using (var scope = app.Services.CreateScope())
{
    var db = scope.ServiceProvider.GetRequiredService<ObservatoryDbContext>();
    db.Database.EnsureCreated();
    db.Database.ExecuteSqlRaw("PRAGMA journal_mode=WAL;");

    var conn = db.Database.GetDbConnection();
    if (conn.State != System.Data.ConnectionState.Open) conn.Open();

    var existingCols = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
    using (var cmd = conn.CreateCommand())
    {
        cmd.CommandText = "PRAGMA table_info(Captures);";
        using var reader = cmd.ExecuteReader();
        while (reader.Read())
        {
            if (!reader.IsDBNull(1)) existingCols.Add(reader.GetString(1));
        }
    }

    if (!existingCols.Contains("LayerOrder"))
        db.Database.ExecuteSqlRaw("ALTER TABLE Captures ADD COLUMN LayerOrder INTEGER NOT NULL DEFAULT 0;");
    if (!existingCols.Contains("Opacity"))
        db.Database.ExecuteSqlRaw("ALTER TABLE Captures ADD COLUMN Opacity REAL NOT NULL DEFAULT 1.0;");
    if (!existingCols.Contains("IsVisible"))
        db.Database.ExecuteSqlRaw("ALTER TABLE Captures ADD COLUMN IsVisible INTEGER NOT NULL DEFAULT 1;");
    if (!existingCols.Contains("FeatherPct"))
        db.Database.ExecuteSqlRaw("ALTER TABLE Captures ADD COLUMN FeatherPct REAL NOT NULL DEFAULT 8.0;");
    if (!existingCols.Contains("ExposureSource"))
        db.Database.ExecuteSqlRaw("ALTER TABLE Captures ADD COLUMN ExposureSource TEXT NULL;");

    // Ensure distinct initial LayerOrder values (older -> lower, newer -> higher/top)
    var orderedCaps = db.Captures.OrderBy(c => c.CreatedUtc).ToList();
    bool dbDirty = false;
    if (orderedCaps.Count > 0 && orderedCaps.All(c => c.LayerOrder == 0))
    {
        for (int i = 0; i < orderedCaps.Count; i++)
        {
            orderedCaps[i].LayerOrder = i + 1;
        }
        dbDirty = true;
    }
    else if (orderedCaps.Any(c => c.LayerOrder == 0))
    {
        int nextOrder = orderedCaps.Max(c => c.LayerOrder) + 1;
        foreach (var cap in orderedCaps.Where(c => c.LayerOrder == 0))
        {
            cap.LayerOrder = nextOrder++;
        }
        dbDirty = true;
    }

    // Backfill real exposure metadata for legacy captures (previously hardcoded to 60s)
    foreach (var cap in orderedCaps.Where(c => string.IsNullOrWhiteSpace(c.ExposureSource)))
    {
        bool resolvedFromTelemetry = false;
        if (cap.HasTelemetry && !string.IsNullOrWhiteSpace(cap.TelemetryJson))
        {
            try
            {
                using var doc = JsonDocument.Parse(cap.TelemetryJson);
                if (doc.RootElement.TryGetProperty("stack_info", out var stProp) && stProp.ValueKind == JsonValueKind.Object)
                {
                    int? fc = stProp.TryGetProperty("frame_count", out var fcP) && fcP.TryGetInt32(out var fcV) && fcV > 0 ? fcV : cap.FrameCount;
                    double? se = stProp.TryGetProperty("single_exposure_sec", out var seP) && seP.TryGetDouble(out var seV) && double.IsFinite(seV) && seV > 0 ? seV : cap.SingleExposureSec;
                    double? ti = stProp.TryGetProperty("total_integration_sec", out var tiP) && tiP.TryGetDouble(out var tiV) && double.IsFinite(tiV) && tiV > 0 ? tiV : null;
                    if (!ti.HasValue && fc.HasValue && se.HasValue) ti = fc.Value * se.Value;
                    if (ti.HasValue && ti.Value > 0)
                    {
                        cap.FrameCount = fc;
                        cap.SingleExposureSec = se;
                        cap.TotalIntegrationSec = ti.Value;
                        cap.ExposureSource = "TELEMETRY";
                        resolvedFromTelemetry = true;
                    }
                }
            }
            catch { }
        }

        if (!resolvedFromTelemetry)
        {
            var capDir = Path.Combine(capturesDir, cap.CaptureId);
            var imgPath = FindCaptureImagePath(capDir, cap.ImageFileName);
            ApplyImageMetadataToRecord(cap, imgPath, overwriteMissingExposure: true);
        }
        dbDirty = true;
    }

    if (dbDirty)
    {
        db.SaveChanges();
    }

    // Ensure ResolvedOverlaps table exists for existing SQLite databases
    db.Database.ExecuteSqlRaw("""
        CREATE TABLE IF NOT EXISTS "ResolvedOverlaps" (
            "PairKey" TEXT NOT NULL CONSTRAINT "PK_ResolvedOverlaps" PRIMARY KEY,
            "CaptureIdA" TEXT NOT NULL,
            "CaptureIdB" TEXT NOT NULL,
            "ResolvedUtc" TEXT NOT NULL
        );
        CREATE INDEX IF NOT EXISTS "IX_ResolvedOverlaps_CaptureIdA" ON "ResolvedOverlaps" ("CaptureIdA");
        CREATE INDEX IF NOT EXISTS "IX_ResolvedOverlaps_CaptureIdB" ON "ResolvedOverlaps" ("CaptureIdB");
        """);

    // Ensure AdminSettings table exists for existing SQLite databases
    db.Database.ExecuteSqlRaw("""
        CREATE TABLE IF NOT EXISTS "AdminSettings" (
            "Key" TEXT NOT NULL CONSTRAINT "PK_AdminSettings" PRIMARY KEY,
            "Value" TEXT NOT NULL,
            "UpdatedUtc" TEXT NOT NULL
        );
        """);

    // Ensure Planetary Observatory tables exist for existing SQLite databases
    db.Database.ExecuteSqlRaw("""
        CREATE TABLE IF NOT EXISTS "CelestialBodies" (
            "Id" TEXT NOT NULL CONSTRAINT "PK_CelestialBodies" PRIMARY KEY,
            "Name" TEXT NOT NULL,
            "Type" TEXT NOT NULL,
            "RadiusKm" REAL NOT NULL,
            "MosaicTextureUrl" TEXT NULL,
            "CoveragePercent" REAL NOT NULL DEFAULT 0.0,
            "UpdatedAt" TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS "PlanetaryCaptures" (
            "Id" TEXT NOT NULL CONSTRAINT "PK_PlanetaryCaptures" PRIMARY KEY,
            "BodyId" TEXT NOT NULL,
            "FileName" TEXT NOT NULL,
            "CapturedAtUtc" TEXT NOT NULL,
            "TelescopeOptics" TEXT NULL,
            "Status" TEXT NOT NULL,
            "ErrorMessage" TEXT NULL,
            "SubsolarLat" REAL NULL,
            "SubsolarLon" REAL NULL,
            "LibrationLat" REAL NULL,
            "LibrationLon" REAL NULL,
            "LayerTextureUrl" TEXT NULL
        );
        CREATE INDEX IF NOT EXISTS "IX_PlanetaryCaptures_BodyId" ON "PlanetaryCaptures" ("BodyId");
        CREATE TABLE IF NOT EXISTS "SurfaceFeatures" (
            "Id" INTEGER NOT NULL CONSTRAINT "PK_SurfaceFeatures" PRIMARY KEY AUTOINCREMENT,
            "BodyId" TEXT NOT NULL,
            "Name" TEXT NOT NULL,
            "FeatureType" TEXT NOT NULL,
            "Latitude" REAL NOT NULL,
            "Longitude" REAL NOT NULL,
            "DiameterKm" REAL NOT NULL
        );
        CREATE INDEX IF NOT EXISTS "IX_SurfaceFeatures_BodyId" ON "SurfaceFeatures" ("BodyId");
        """);

    // Seed default celestial bodies if missing
    var defaultBodies = new[]
    {
        new CelestialBody { Id = "moon", Name = "Lua", Type = "Solid", RadiusKm = 1737.4, MosaicTextureUrl = null, CoveragePercent = 0.0, UpdatedAt = DateTime.UtcNow },
        new CelestialBody { Id = "jupiter", Name = "Júpiter", Type = "GasGiant", RadiusKm = 69911.0, MosaicTextureUrl = null, CoveragePercent = 0.0, UpdatedAt = DateTime.UtcNow },
        new CelestialBody { Id = "saturn", Name = "Saturno", Type = "GasGiant", RadiusKm = 58232.0, MosaicTextureUrl = null, CoveragePercent = 0.0, UpdatedAt = DateTime.UtcNow },
        new CelestialBody { Id = "mars", Name = "Marte", Type = "Solid", RadiusKm = 3389.5, MosaicTextureUrl = null, CoveragePercent = 0.0, UpdatedAt = DateTime.UtcNow }
    };
    bool planetarySeedDirty = false;
    foreach (var b in defaultBodies)
    {
        if (!db.CelestialBodies.Any(x => x.Id == b.Id))
        {
            db.CelestialBodies.Add(b);
            planetarySeedDirty = true;
        }
        Directory.CreateDirectory(Path.Combine(bodiesDir, b.Id, "raw"));
        Directory.CreateDirectory(Path.Combine(bodiesDir, b.Id, "layers"));
    }

    // Seed IAU SurfaceFeatures from offline JSON (or minimal built-in fallback)
    if (!db.SurfaceFeatures.Any())
    {
        var jsonSource = File.Exists(planetaryFeaturesJsonPath)
            ? planetaryFeaturesJsonPath
            : (File.Exists(lunarFeaturesJsonPath) ? lunarFeaturesJsonPath : null);
        if (jsonSource is not null)
        {
            try
            {
                using var fdoc = JsonDocument.Parse(File.ReadAllText(jsonSource));
                if (fdoc.RootElement.ValueKind == JsonValueKind.Array)
                {
                    foreach (var el in fdoc.RootElement.EnumerateArray())
                    {
                        var fBody = el.TryGetProperty("body_id", out var bp) ? bp.GetString() : "moon";
                        var fName = el.TryGetProperty("name", out var np) ? np.GetString() : null;
                        if (string.IsNullOrWhiteSpace(fName)) continue;
                        var fType = el.TryGetProperty("type", out var tp) ? tp.GetString() : "Crater";
                        var fLat = el.TryGetProperty("lat", out var lap) && lap.TryGetDouble(out var lav) ? lav : 0.0;
                        var fLon = el.TryGetProperty("lon", out var lop) && lop.TryGetDouble(out var lov) ? lov : 0.0;
                        var fDiam = el.TryGetProperty("diameter_km", out var dp) && dp.TryGetDouble(out var dv) ? dv : 0.0;
                        db.SurfaceFeatures.Add(new SurfaceFeature
                        {
                            BodyId = string.IsNullOrWhiteSpace(fBody) ? "moon" : fBody.Trim().ToLowerInvariant(),
                            Name = fName.Trim(),
                            FeatureType = string.IsNullOrWhiteSpace(fType) ? "Crater" : fType.Trim(),
                            Latitude = fLat,
                            Longitude = fLon,
                            DiameterKm = fDiam
                        });
                        planetarySeedDirty = true;
                    }
                }
            }
            catch { }
        }
        else
        {
            var fallbackFeatures = new[]
            {
                new SurfaceFeature { BodyId = "moon", Name = "Tycho", FeatureType = "Crater", Latitude = -43.31, Longitude = -11.36, DiameterKm = 85.3 },
                new SurfaceFeature { BodyId = "moon", Name = "Copernicus", FeatureType = "Crater", Latitude = 9.62, Longitude = -20.08, DiameterKm = 96.1 },
                new SurfaceFeature { BodyId = "moon", Name = "Plato", FeatureType = "Crater", Latitude = 51.62, Longitude = -9.38, DiameterKm = 100.7 },
                new SurfaceFeature { BodyId = "moon", Name = "Clavius", FeatureType = "Crater", Latitude = -58.62, Longitude = -14.73, DiameterKm = 230.8 },
                new SurfaceFeature { BodyId = "moon", Name = "Mare Tranquillitatis", FeatureType = "Mare", Latitude = 8.35, Longitude = 30.83, DiameterKm = 875.8 },
                new SurfaceFeature { BodyId = "moon", Name = "Mare Imbrium", FeatureType = "Mare", Latitude = 34.72, Longitude = -14.91, DiameterKm = 1145.5 },
                new SurfaceFeature { BodyId = "moon", Name = "Montes Apenninus", FeatureType = "Mons", Latitude = 19.87, Longitude = -0.03, DiameterKm = 600.0 }
            };
            db.SurfaceFeatures.AddRange(fallbackFeatures);
            planetarySeedDirty = true;
        }
    }

    if (planetarySeedDirty)
    {
        db.SaveChanges();
    }

    var adminAuth = scope.ServiceProvider.GetRequiredService<AdminAuthService>();
    adminAuth.Initialize(db);
}

// Serve static web UI (offline OpenSeadragon + Observatory interface)
app.UseDefaultFiles();
app.UseStaticFiles();

// Protect sensitive static artifacts (/solved/* and /captures/*.json) from unauthenticated access
app.Use(async (ctx, next) =>
{
    var path = ctx.Request.Path;
    if (path.StartsWithSegments("/solved", StringComparison.OrdinalIgnoreCase))
    {
        var auth = ctx.RequestServices.GetRequiredService<AdminAuthService>();
        if (!auth.IsAdmin(ctx))
        {
            ctx.Response.StatusCode = StatusCodes.Status401Unauthorized;
            return;
        }
    }
    else if (path.StartsWithSegments("/captures", StringComparison.OrdinalIgnoreCase) &&
             path.Value is not null &&
             path.Value.EndsWith(".json", StringComparison.OrdinalIgnoreCase))
    {
        var auth = ctx.RequestServices.GetRequiredService<AdminAuthService>();
        if (!auth.IsAdmin(ctx))
        {
            ctx.Response.StatusCode = StatusCodes.Status401Unauthorized;
            return;
        }
    }

    await next();
});

var contentTypeProvider = new FileExtensionContentTypeProvider();
contentTypeProvider.Mappings[".tiff"] = "image/tiff";
contentTypeProvider.Mappings[".tif"] = "image/tiff";
contentTypeProvider.Mappings[".webp"] = "image/webp";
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

app.UseStaticFiles(new StaticFileOptions
{
    FileProvider = new PhysicalFileProvider(bodiesDir),
    RequestPath = "/bodies_data",
    ContentTypeProvider = contentTypeProvider,
    OnPrepareResponse = ctx =>
    {
        ctx.Context.Response.Headers.CacheControl = "no-cache, must-revalidate";
    }
});

app.UseRouting();

app.Use(async (ctx, next) =>
{
    var endpoint = ctx.GetEndpoint();
    if (endpoint is not null)
    {
        if (endpoint.Metadata.GetMetadata<RequireLoopbackMetadata>() is not null &&
            !AdminAuthService.IsLoopbackRequest(ctx))
        {
            ctx.Response.StatusCode = StatusCodes.Status403Forbidden;
            await ctx.Response.WriteAsJsonAsync(new { error = "Acesso restrito ao loopback local." });
            return;
        }

        if (endpoint.Metadata.GetMetadata<RequireAdminMetadata>() is not null)
        {
            var auth = ctx.RequestServices.GetRequiredService<AdminAuthService>();
            if (!auth.IsAdmin(ctx))
            {
                ctx.Response.StatusCode = StatusCodes.Status401Unauthorized;
                await ctx.Response.WriteAsJsonAsync(new { error = "Acesso restrito ao administrador." });
                return;
            }
        }
    }

    await next();
});

static bool IsSafeCaptureId(string? id)
{
    if (string.IsNullOrWhiteSpace(id)) return false;
    if (id.Length > 80) return false;
    if (id is "." or "..") return false;
    foreach (var ch in id)
    {
        if (!char.IsAsciiLetterOrDigit(ch) && ch is not ('-' or '_'))
            return false;
    }
    return true;
}

static bool TryResolveChildPath(string normalizedBaseDirWithSlash, string relativeSegment, out string fullPath)
{
    fullPath = string.Empty;
    if (string.IsNullOrWhiteSpace(relativeSegment)) return false;
    try
    {
        var combined = Path.GetFullPath(Path.Combine(normalizedBaseDirWithSlash, relativeSegment));
        if (!combined.StartsWith(normalizedBaseDirWithSlash, StringComparison.OrdinalIgnoreCase) ||
            string.Equals(combined.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar) + Path.DirectorySeparatorChar,
                          normalizedBaseDirWithSlash,
                          StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }
        fullPath = combined;
        return true;
    }
    catch
    {
        return false;
    }
}

static List<string> GetLocalLanUrls(int port, string scheme)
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
                if (IPAddress.IsLoopback(ua.Address))
                    continue;

                if (ua.Address.AddressFamily == AddressFamily.InterNetwork)
                {
                    urls.Add($"{scheme}://{ua.Address}:{port}");
                }
                else if (ua.Address.AddressFamily == AddressFamily.InterNetworkV6 &&
                         !ua.Address.IsIPv6LinkLocal &&
                         !ua.Address.IsIPv6Multicast &&
                         !ua.Address.IsIPv6Teredo)
                {
                    var ipText = ua.Address.ToString();
                    var scopeIdx = ipText.IndexOf('%');
                    if (scopeIdx >= 0) ipText = ipText[..scopeIdx];
                    urls.Add($"{scheme}://[{ipText}]:{port}");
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
        var candidateId = cidProp.GetString()!.Trim();
        if (IsSafeCaptureId(candidateId))
        {
            record.CaptureId = candidateId;
        }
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
        if (stProp.TryGetProperty("frame_count", out var fc) && fc.TryGetInt32(out var fcVal) && fcVal > 0)
            record.FrameCount = fcVal;
        if (stProp.TryGetProperty("single_exposure_sec", out var se) && se.TryGetDouble(out var seVal) && double.IsFinite(seVal) && seVal > 0)
            record.SingleExposureSec = seVal;
        if (stProp.TryGetProperty("total_integration_sec", out var ti) && ti.TryGetDouble(out var tiVal) && double.IsFinite(tiVal) && tiVal > 0)
            record.TotalIntegrationSec = tiVal;
        else if (record.FrameCount is > 0 && record.SingleExposureSec is > 0)
            record.TotalIntegrationSec = record.FrameCount.Value * record.SingleExposureSec.Value;

        if (record.TotalIntegrationSec is > 0)
            record.ExposureSource = "TELEMETRY";

        if (stProp.TryGetProperty("iso", out var iso) && iso.TryGetInt32(out var isoVal) && isoVal > 0)
            record.Iso = isoVal;
    }
}

static string? FindCaptureImagePath(string capDir, string? imageFileName)
{
    if (!string.IsNullOrWhiteSpace(imageFileName))
    {
        var direct = Path.Combine(capDir, imageFileName);
        if (File.Exists(direct)) return direct;
    }
    if (!Directory.Exists(capDir)) return null;
    foreach (var path in Directory.EnumerateFiles(capDir).OrderBy(p => p, StringComparer.OrdinalIgnoreCase))
    {
        var name = Path.GetFileName(path);
        if (name.Equals("preview_stretched.jpg", StringComparison.OrdinalIgnoreCase)) continue;
        var ext = Path.GetExtension(name);
        if (ext.Equals(".tiff", StringComparison.OrdinalIgnoreCase)
            || ext.Equals(".tif", StringComparison.OrdinalIgnoreCase)
            || ext.Equals(".png", StringComparison.OrdinalIgnoreCase)
            || ext.Equals(".jpg", StringComparison.OrdinalIgnoreCase)
            || ext.Equals(".jpeg", StringComparison.OrdinalIgnoreCase)
            || ext.Equals(".webp", StringComparison.OrdinalIgnoreCase))
        {
            return path;
        }
    }
    return null;
}

static void ApplyImageMetadataToRecord(CaptureRecord record, string? imagePath, bool overwriteMissingExposure)
{
    var meta = !string.IsNullOrWhiteSpace(imagePath)
        ? ImageMetadataExtractor.ExtractFromFile(imagePath)
        : new ImageMetadataResult(null, null, null, null);

    if (meta.ExposureSec.HasValue && meta.ExposureSec.Value > 0)
    {
        record.SingleExposureSec = meta.ExposureSec.Value;
        record.TotalIntegrationSec = record.FrameCount is > 0
            ? Math.Round(meta.ExposureSec.Value * record.FrameCount.Value, 6)
            : meta.ExposureSec.Value;
        record.ExposureSource = meta.ExposureSource ?? "EXIF";
    }
    else if (overwriteMissingExposure)
    {
        record.SingleExposureSec = null;
        record.TotalIntegrationSec = null;
        record.ExposureSource = "NONE";
    }

    if (!record.Iso.HasValue && meta.Iso.HasValue && meta.Iso.Value > 0)
        record.Iso = meta.Iso.Value;

    if (string.IsNullOrWhiteSpace(record.DeviceModel) && !string.IsNullOrWhiteSpace(meta.DeviceModel))
        record.DeviceModel = meta.DeviceModel;
}

// --- API Endpoints ---

static IResult UnauthorizedAdminResult() =>
    Results.Json(new { error = "Acesso restrito ao administrador." }, statusCode: StatusCodes.Status401Unauthorized);

app.MapGet("/api/auth/status", (HttpContext ctx, AdminAuthService auth) =>
{
    return Results.Ok(new
    {
        setupRequired = auth.IsSetupRequired,
        isAdmin = auth.IsAdmin(ctx)
    });
});

app.MapPost("/api/auth/setup", async (
    HttpContext ctx,
    AuthPasswordRequestDto req,
    ObservatoryDbContext db,
    AdminAuthService auth) =>
{
    if (!AdminAuthService.IsPrivateLanOrLoopback(ctx))
    {
        return Results.Json(
            new { error = "Configuração inicial de senha permitida apenas na máquina local ou na mesma rede local." },
            statusCode: StatusCodes.Status403Forbidden);
    }

    if (auth.IsRateLimited(ctx))
    {
        return Results.Json(
            new { error = "Muitas tentativas. Aguarde alguns minutos." },
            statusCode: StatusCodes.Status429TooManyRequests);
    }

    if (!auth.IsSetupRequired)
    {
        auth.RecordFailedAttempt(ctx);
        return Results.Json(
            new { error = "Administrador já configurado." },
            statusCode: StatusCodes.Status403Forbidden);
    }

    var password = req.Password ?? string.Empty;
    if (password.Length < 6)
    {
        auth.RecordFailedAttempt(ctx);
        return Results.BadRequest(new { error = "A senha deve ter pelo menos 6 caracteres." });
    }

    var created = await auth.TrySetupPasswordAsync(db, password);
    if (!created)
    {
        auth.RecordFailedAttempt(ctx);
        return Results.Json(
            new { error = "Administrador já configurado." },
            statusCode: StatusCodes.Status403Forbidden);
    }

    auth.ClearFailedAttempts(ctx);
    auth.SetSessionCookie(ctx);
    return Results.Ok(new { setupRequired = false, isAdmin = true });
});

app.MapPost("/api/auth/login", (
    HttpContext ctx,
    AuthPasswordRequestDto req,
    AdminAuthService auth) =>
{
    if (auth.IsRateLimited(ctx))
    {
        return Results.Json(
            new { error = "Muitas tentativas. Aguarde alguns minutos." },
            statusCode: StatusCodes.Status429TooManyRequests);
    }

    if (auth.IsSetupRequired)
    {
        return Results.BadRequest(new { error = "Configuração inicial necessária." });
    }

    if (!auth.VerifyCurrentPassword(req.Password))
    {
        auth.RecordFailedAttempt(ctx);
        return Results.Json(
            new { error = "Senha incorreta." },
            statusCode: StatusCodes.Status401Unauthorized);
    }

    auth.ClearFailedAttempts(ctx);
    auth.SetSessionCookie(ctx);
    return Results.Ok(new { setupRequired = false, isAdmin = true });
});

app.MapPost("/api/auth/logout", (HttpContext ctx, AdminAuthService auth) =>
{
    auth.ClearSessionCookie(ctx);
    return Results.Ok(new { setupRequired = auth.IsSetupRequired, isAdmin = false });
});

app.MapPost("/api/auth/change-password", async (
    HttpContext ctx,
    ChangePasswordRequestDto req,
    ObservatoryDbContext db,
    AdminAuthService auth) =>
{
    if (!auth.IsAdmin(ctx))
    {
        return UnauthorizedAdminResult();
    }

    if (!auth.VerifyCurrentPassword(req.CurrentPassword))
    {
        return Results.Json(
            new { error = "Senha atual incorreta." },
            statusCode: StatusCodes.Status401Unauthorized);
    }

    var newPassword = req.NewPassword ?? string.Empty;
    if (newPassword.Length < 6)
    {
        return Results.BadRequest(new { error = "A nova senha deve ter pelo menos 6 caracteres." });
    }

    await auth.UpdatePasswordAsync(db, newPassword);
    auth.SetSessionCookie(ctx);
    return Results.Ok(new { ok = true });
});

app.MapGet("/api/health", async (HttpContext ctx, AdminAuthService auth, PythonEngineClient py) =>
{
    if (!auth.IsAdmin(ctx))
    {
        return Results.Ok(new
        {
            status = "ok",
            timestampUtc = DateTime.UtcNow.ToString("O")
        });
    }

    var (pyHealthy, _, _, _, hw, reprocessStatus) = await py.GetEngineStatusWithHardwareAsync();
    return Results.Ok(new
    {
        status = "ok",
        https = httpsEnabled,
        pythonEngineOnline = pyHealthy,
        hardware = hw,
        reprocessStatus,
        localLanUrls = GetLocalLanUrls(webPort, webScheme),
        timestampUtc = DateTime.UtcNow.ToString("O")
    });
});

app.MapGet("/api/hardware/status", async (PythonEngineClient py) =>
{
    var hw = await py.GetHardwareStatusAsync();
    return hw is null ? Results.StatusCode(503) : Results.Ok(hw);
}).WithMetadata(new RequireAdminMetadata());

app.MapPut("/api/hardware/mode", async (SetHardwareModeRequestDto req, PythonEngineClient py) =>
{
    var mode = (req.Mode ?? string.Empty).Trim().ToLowerInvariant();
    if (mode is not ("auto" or "gpu" or "cpu"))
        return Results.BadRequest(new { error = "Modo inválido. Use 'auto', 'gpu' ou 'cpu'." });

    var hw = await py.SetHardwareModeAsync(mode);
    return hw is null ? Results.StatusCode(503) : Results.Ok(hw);
}).WithMetadata(new RequireAdminMetadata());

static bool IsSupportedImageFile(IFormFile file)
{
    if (file.Length == 0) return false;
    if (string.Equals(file.Name, "preview_stretched.jpg", StringComparison.OrdinalIgnoreCase) ||
        string.Equals(file.Name, "telemetry.json", StringComparison.OrdinalIgnoreCase))
        return false;

    var ext = Path.GetExtension(file.FileName);
    return ext.Equals(".tiff", StringComparison.OrdinalIgnoreCase)
        || ext.Equals(".tif", StringComparison.OrdinalIgnoreCase)
        || ext.Equals(".png", StringComparison.OrdinalIgnoreCase)
        || ext.Equals(".jpg", StringComparison.OrdinalIgnoreCase)
        || ext.Equals(".jpeg", StringComparison.OrdinalIgnoreCase)
        || ext.Equals(".webp", StringComparison.OrdinalIgnoreCase);
}

static string SanitizeImageFileName(IFormFile file)
{
    if (string.Equals(file.Name, "stacked_linear.tiff", StringComparison.OrdinalIgnoreCase) ||
        string.Equals(Path.GetFileName(file.FileName), "stacked_linear.tiff", StringComparison.OrdinalIgnoreCase))
    {
        return "stacked_linear.tiff";
    }

    var rawName = Path.GetFileName(file.FileName ?? string.Empty).Trim();
    var invalid = Path.GetInvalidFileNameChars();
    var cleaned = new string(rawName.Select(ch => invalid.Contains(ch) ? '_' : ch).ToArray());
    var ext = Path.GetExtension(cleaned).ToLowerInvariant();
    if (string.IsNullOrWhiteSpace(ext)) ext = ".tiff";

    var stem = Path.GetFileNameWithoutExtension(cleaned);
    if (string.IsNullOrWhiteSpace(stem) ||
        cleaned.Equals("preview_stretched.jpg", StringComparison.OrdinalIgnoreCase) ||
        cleaned.Equals("telemetry.json", StringComparison.OrdinalIgnoreCase))
    {
        return $"input{ext}";
    }

    return $"{stem}{ext}";
}

async Task<(CaptureRecord Record, bool Queued)> SaveSingleCaptureAsync(
    IFormFile imageFile,
    IFormFile? previewFile,
    string? telemetryRaw,
    ObservatoryDbContext db,
    PythonEngineClient pyClient)
{
    var nextLayerOrder = (await db.Captures.MaxAsync(c => (int?)c.LayerOrder) ?? 0) + 1;
    var captureId = Guid.NewGuid().ToString();
    var record = new CaptureRecord
    {
        CaptureId = captureId,
        CreatedUtc = DateTime.UtcNow,
        Status = "PENDING",
        HasTelemetry = !string.IsNullOrWhiteSpace(telemetryRaw),
        TelemetryJson = telemetryRaw,
        IsBlindSolve = string.IsNullOrWhiteSpace(telemetryRaw),
        TotalIntegrationSec = null,
        ExposureSource = null,
        LayerOrder = nextLayerOrder,
        Opacity = 1.0,
        IsVisible = true,
        FeatherPct = 8.0
    };

    if (!string.IsNullOrWhiteSpace(telemetryRaw))
    {
        PopulateTelemetryFields(record, telemetryRaw);
    }

    // Ensure safe, unique folder even if client resends same or malformed capture_id
    if (!IsSafeCaptureId(record.CaptureId) || await db.Captures.AnyAsync(c => c.CaptureId == record.CaptureId))
    {
        record.CaptureId = Guid.NewGuid().ToString();
    }

    if (!TryResolveChildPath(capturesDirFull, record.CaptureId, out var capDir))
    {
        throw new InvalidOperationException("Invalid capture directory identifier.");
    }
    Directory.CreateDirectory(capDir);

    var savedImageName = SanitizeImageFileName(imageFile);
    record.ImageFileName = savedImageName;

    var imgDestPath = Path.Combine(capDir, savedImageName);
    await using (var fs = File.Create(imgDestPath))
    {
        await imageFile.CopyToAsync(fs);
    }

    if (!record.TotalIntegrationSec.HasValue || record.TotalIntegrationSec.Value <= 0)
    {
        ApplyImageMetadataToRecord(record, imgDestPath, overwriteMissingExposure: true);
    }

    if (previewFile is not null && previewFile.Length > 0)
    {
        record.PreviewFileName = "preview_stretched.jpg";
        var prevPath = Path.Combine(capDir, "preview_stretched.jpg");
        await using var fsPrev = File.Create(prevPath);
        await previewFile.CopyToAsync(fsPrev);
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
        record.ErrorMessage = $"Aguardando motor científico Python ({pyClient.BaseUrl}).";
        await db.SaveChangesAsync();
    }

    return (record, queued);
}

app.MapPost("/api/captures/upload", async (
    HttpContext ctx,
    HttpRequest request,
    ObservatoryDbContext db,
    PythonEngineClient pyClient,
    AdminAuthService auth) =>
{
    bool isAdmin = auth.IsAdmin(ctx);
    if (!isAdmin && !AdminAuthService.IsPrivateLanOrLoopback(ctx))
        return UnauthorizedAdminResult();

    if (!request.HasFormContentType)
        return isAdmin
            ? Results.BadRequest(new { error = "Expected multipart/form-data" })
            : UnauthorizedAdminResult();

    var form = await request.ReadFormAsync();
    if (!isAdmin)
    {
        var hasStackedTiff = form.Files.GetFile("stacked_linear.tiff") is not null;
        var hasTelemetryJson = form.Files.GetFile("telemetry.json") is not null;
        if (!hasStackedTiff || !hasTelemetryJson)
            return UnauthorizedAdminResult();
    }

    var tiffFormFile = form.Files.GetFile("stacked_linear.tiff")
        ?? form.Files.GetFile("image")
        ?? form.Files.FirstOrDefault(IsSupportedImageFile);

    if (tiffFormFile is null || tiffFormFile.Length == 0)
        return Results.BadRequest(new { error = "Missing science image file (stacked_linear.tiff or image)." });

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

    var previewFormFile = form.Files.GetFile("preview_stretched.jpg");

    try
    {
        var (record, queued) = await SaveSingleCaptureAsync(tiffFormFile, previewFormFile, telemetryRaw, db, pyClient);
        return Results.Accepted($"/api/captures/{record.CaptureId}", new
        {
            capture_id = record.CaptureId,
            status = record.Status,
            has_telemetry = record.HasTelemetry,
            queued_to_engine = queued
        });
    }
    catch (Exception ex)
    {
        return Results.BadRequest(new { error = $"Invalid upload or telemetry.json: {ex.Message}" });
    }
});

app.MapPost("/api/captures/upload-batch", async (
    HttpRequest request,
    ObservatoryDbContext db,
    PythonEngineClient pyClient) =>
{
    if (!request.HasFormContentType)
        return Results.BadRequest(new { error = "Expected multipart/form-data" });

    var form = await request.ReadFormAsync();
    var imageFiles = form.Files.Where(IsSupportedImageFile).ToList();
    if (imageFiles.Count == 0)
        return Results.BadRequest(new { error = "Nenhuma imagem válida encontrada no lote." });

    var jsonMap = new Dictionary<string, IFormFile>(StringComparer.OrdinalIgnoreCase);
    foreach (var f in form.Files)
    {
        if (Path.GetExtension(f.FileName).Equals(".json", StringComparison.OrdinalIgnoreCase) && f.Length > 0)
        {
            var baseName = Path.GetFileName(f.FileName);
            jsonMap[baseName] = f;
        }
    }

    var results = new List<object>();
    int accepted = 0;
    int failed = 0;

    foreach (var img in imageFiles)
    {
        var fileName = Path.GetFileName(img.FileName);
        var stem = Path.GetFileNameWithoutExtension(fileName);
        IFormFile? matchedTel = null;

        if (jsonMap.TryGetValue($"{stem}.json", out var t1)) matchedTel = t1;
        else if (jsonMap.TryGetValue($"{stem}_telemetry.json", out var t2)) matchedTel = t2;
        else if (imageFiles.Count == 1 && jsonMap.TryGetValue("telemetry.json", out var t3)) matchedTel = t3;

        string? telemetryRaw = null;
        if (matchedTel is not null)
        {
            using var sr = new StreamReader(matchedTel.OpenReadStream());
            telemetryRaw = await sr.ReadToEndAsync();
        }

        try
        {
            var (record, queued) = await SaveSingleCaptureAsync(img, null, telemetryRaw, db, pyClient);
            accepted++;
            results.Add(new
            {
                file_name = fileName,
                capture_id = record.CaptureId,
                status = record.Status,
                has_telemetry = record.HasTelemetry,
                queued_to_engine = queued
            });
        }
        catch (Exception ex)
        {
            failed++;
            results.Add(new
            {
                file_name = fileName,
                error = ex.Message
            });
        }
    }

    return Results.Accepted(value: new
    {
        total = imageFiles.Count,
        accepted,
        failed,
        items = results
    });
}).WithMetadata(new RequireAdminMetadata());

app.MapPost("/api/captures/retry-failed", async (
    ObservatoryDbContext db,
    PythonEngineClient pyClient) =>
{
    var failedCaps = await db.Captures.Where(c => c.Status == "FAILED").ToListAsync();
    if (failedCaps.Count == 0)
    {
        return Results.Ok(new { queued = 0, total_failed = 0 });
    }

    foreach (var cap in failedCaps)
    {
        cap.Status = "PENDING";
        cap.ErrorMessage = null;
    }
    await db.SaveChangesAsync();

    int queuedCount = 0;
    foreach (var cap in failedCaps)
    {
        if (await pyClient.EnqueueCaptureAsync(cap.CaptureId))
        {
            queuedCount++;
        }
        else
        {
            cap.ErrorMessage = $"Aguardando motor científico Python ({pyClient.BaseUrl}).";
        }
    }
    if (queuedCount < failedCaps.Count)
    {
        await db.SaveChangesAsync();
    }

    return Results.Accepted(value: new { queued = queuedCount, total_failed = failedCaps.Count });
}).WithMetadata(new RequireAdminMetadata());

app.MapPost("/api/captures/process-pending", async (PythonEngineClient pyClient) =>
{
    var ok = await pyClient.ProcessPendingCapturesAsync();
    return ok ? Results.Accepted() : Results.StatusCode(503);
}).WithMetadata(new RequireAdminMetadata());

var technicalMetaCache = new ConcurrentDictionary<string, CachedTechnicalMeta>(StringComparer.Ordinal);

async Task<WcsParsedMeta> ParseWcsJsonAsync(string? wcsPath)
{
    if (string.IsNullOrWhiteSpace(wcsPath))
        return new WcsParsedMeta(null, null, null, null, null, null, null, null, null, null, null, null);

    var raw = await TryReadAllTextSharedAsync(wcsPath);
    if (string.IsNullOrWhiteSpace(raw))
        return new WcsParsedMeta(null, null, null, null, null, null, null, null, null, null, null, null);

    try
    {
        using var doc = JsonDocument.Parse(raw);
        var r = doc.RootElement;

        int? imgW = r.TryGetProperty("image_width", out var iwP) && iwP.TryGetInt32(out var iw) && iw > 0 ? iw : null;
        int? imgH = r.TryGetProperty("image_height", out var ihP) && ihP.TryGetInt32(out var ih) && ih > 0 ? ih : null;
        double? pxScale = r.TryGetProperty("pixel_scale_arcsec", out var psP) && psP.TryGetDouble(out var ps) && double.IsFinite(ps) && ps > 0
            ? Math.Round(ps, 4)
            : null;
        double? skyAreaSqDeg = r.TryGetProperty("sky_area_sq_deg", out var saP) && saP.TryGetDouble(out var sa) && double.IsFinite(sa) && sa > 0
            ? Math.Round(sa, 2)
            : null;

        string? explicitProj = r.TryGetProperty("projection", out var projP) && projP.ValueKind == JsonValueKind.String
            ? projP.GetString()
            : null;

        static double[]? ParseDoubleArray(JsonElement root, string propName)
        {
            if (!root.TryGetProperty(propName, out var arrEl) || arrEl.ValueKind != JsonValueKind.Array)
                return null;
            int len = arrEl.GetArrayLength();
            if (len == 0) return null;
            var arr = new double[len];
            int idx = 0;
            foreach (var item in arrEl.EnumerateArray())
            {
                if (!item.TryGetDouble(out var val) || !double.IsFinite(val))
                    return null;
                arr[idx++] = val;
            }
            return arr;
        }

        double[]? aSip = ParseDoubleArray(r, "a_sip");
        double[]? bSip = ParseDoubleArray(r, "b_sip");
        int aSipLen = aSip?.Length ?? 0;
        double? sipNorm = r.TryGetProperty("sip_norm", out var snP) && snP.TryGetDouble(out var sn) && double.IsFinite(sn) && sn > 0
            ? sn
            : null;

        string wcsProj = !string.IsNullOrWhiteSpace(explicitProj)
            ? explicitProj!
            : (aSipLen > 0 ? "TAN-SIP" : "TAN");
        int sipOrder = wcsProj.Equals("EQUIRECTANGULAR", StringComparison.OrdinalIgnoreCase)
            ? 0
            : (aSipLen >= 7 ? 3 : (aSipLen >= 3 ? 2 : 0));

        double? crpixX = r.TryGetProperty("crpix_x", out var cxP) && cxP.TryGetDouble(out var cx) && double.IsFinite(cx) ? Math.Round(cx, 3) : null;
        double? crpixY = r.TryGetProperty("crpix_y", out var cyP) && cyP.TryGetDouble(out var cy) && double.IsFinite(cy) ? Math.Round(cy, 3) : null;

        double[][]? cdMatrix = null;
        if (r.TryGetProperty("cd", out var cdP) && cdP.ValueKind == JsonValueKind.Array && cdP.GetArrayLength() == 2)
        {
            var row0 = cdP[0];
            var row1 = cdP[1];
            if (row0.ValueKind == JsonValueKind.Array && row0.GetArrayLength() == 2 &&
                row1.ValueKind == JsonValueKind.Array && row1.GetArrayLength() == 2 &&
                row0[0].TryGetDouble(out var c00) && row0[1].TryGetDouble(out var c01) &&
                row1[0].TryGetDouble(out var c10) && row1[1].TryGetDouble(out var c11) &&
                double.IsFinite(c00) && double.IsFinite(c01) && double.IsFinite(c10) && double.IsFinite(c11))
            {
                cdMatrix = new[]
                {
                    new[] { c00, c01 },
                    new[] { c10, c11 }
                };
            }
        }

        return new WcsParsedMeta(imgW, imgH, pxScale, wcsProj, sipOrder, crpixX, crpixY, cdMatrix, skyAreaSqDeg, aSip, bSip, sipNorm);
    }
    catch
    {
        return new WcsParsedMeta(null, null, null, null, null, null, null, null, null, null, null, null);
    }
}

async Task<CachedTechnicalMeta> GetTechnicalMetaAsync(CaptureRecord cap)
{
    var capDir = Path.Combine(capturesDir, cap.CaptureId);
    var imgPath = FindCaptureImagePath(capDir, cap.ImageFileName);

    var defaultWcsPath = Path.Combine(solvedDir, $"{cap.CaptureId}_wcs.json");
    string? wcsPath = File.Exists(defaultWcsPath)
        ? defaultWcsPath
        : (!string.IsNullOrWhiteSpace(cap.WcsJsonPath) && File.Exists(cap.WcsJsonPath) ? cap.WcsJsonPath : null);

    long imgTicks = imgPath is not null && File.Exists(imgPath) ? File.GetLastWriteTimeUtc(imgPath).Ticks : -1L;
    long wcsTicks = wcsPath is not null && File.Exists(wcsPath) ? File.GetLastWriteTimeUtc(wcsPath).Ticks : -1L;

    if (technicalMetaCache.TryGetValue(cap.CaptureId, out var cached) &&
        cached.ImageTicks == imgTicks &&
        cached.WcsTicks == wcsTicks &&
        string.Equals(cached.ImagePath, imgPath, StringComparison.Ordinal) &&
        string.Equals(cached.WcsPath, wcsPath, StringComparison.Ordinal))
    {
        return cached;
    }

    var imgMeta = ImageMetadataExtractor.ExtractDetailedFromFile(imgPath ?? string.Empty);
    var wcsMeta = await ParseWcsJsonAsync(wcsPath);
    var fresh = new CachedTechnicalMeta(imgTicks, imgPath, wcsTicks, wcsPath, imgMeta, wcsMeta);
    technicalMetaCache[cap.CaptureId] = fresh;
    return fresh;
}

static (double X, double Y, double Z) RaDecToUnitVec(double raDeg, double decDeg)
{
    double r = raDeg * Math.PI / 180.0;
    double d = decDeg * Math.PI / 180.0;
    double cd = Math.Cos(d);
    return (cd * Math.Cos(r), cd * Math.Sin(r), Math.Sin(d));
}

static double? ComputeSkyAreaSqDeg(CaptureRecord cap)
{
    if (!string.IsNullOrWhiteSpace(cap.FootprintJson) && cap.SolvedRaDeg.HasValue && cap.SolvedDecDeg.HasValue)
    {
        try
        {
            var raw = JsonSerializer.Deserialize<List<List<double>>>(cap.FootprintJson);
            if (raw is not null && raw.Count >= 3)
            {
                var verts = new List<(double X, double Y, double Z)>(raw.Count);
                foreach (var pt in raw)
                {
                    if (pt.Count >= 2 && double.IsFinite(pt[0]) && double.IsFinite(pt[1]))
                    {
                        verts.Add(RaDecToUnitVec(pt[0], pt[1]));
                    }
                }

                if (verts.Count >= 3)
                {
                    var v0 = RaDecToUnitVec(cap.SolvedRaDeg.Value, cap.SolvedDecDeg.Value);
                    double sumSr = 0.0;
                    int n = verts.Count;
                    for (int i = 0; i < n; i++)
                    {
                        var v1 = verts[i];
                        var v2 = verts[(i + 1) % n];

                        double cx = v1.Y * v2.Z - v1.Z * v2.Y;
                        double cy = v1.Z * v2.X - v1.X * v2.Z;
                        double cz = v1.X * v2.Y - v1.Y * v2.X;
                        double det = v0.X * cx + v0.Y * cy + v0.Z * cz;

                        double d01 = v0.X * v1.X + v0.Y * v1.Y + v0.Z * v1.Z;
                        double d12 = v1.X * v2.X + v1.Y * v2.Y + v1.Z * v2.Z;
                        double d20 = v2.X * v0.X + v2.Y * v0.Y + v2.Z * v0.Z;
                        double denom = 1.0 + d01 + d12 + d20;

                        sumSr += 2.0 * Math.Atan2(det, denom);
                    }

                    const double rad2ToDeg2 = (180.0 / Math.PI) * (180.0 / Math.PI);
                    double sqDeg = Math.Abs(sumSr) * rad2ToDeg2;
                    if (double.IsFinite(sqDeg) && sqDeg > 0)
                    {
                        return Math.Round(sqDeg, 2);
                    }
                }
            }
        }
        catch { }
    }

    if (cap.SolvedFovHorizontalDeg.HasValue && cap.SolvedFovVerticalDeg.HasValue)
    {
        double fallback = cap.SolvedFovHorizontalDeg.Value * cap.SolvedFovVerticalDeg.Value;
        if (double.IsFinite(fallback) && fallback > 0)
            return Math.Round(fallback, 2);
    }

    return null;
}

static void PopulateTechnicalMeta(CaptureTechnicalMetadataDto dto, CaptureRecord cap, CachedTechnicalMeta cached)
{
    var img = cached.ImageMeta;
    var wcs = cached.WcsMeta;

    int? width = img.ImageWidth ?? wcs.ImageWidth;
    int? height = img.ImageHeight ?? wcs.ImageHeight;
    double? megapixels = (width is > 0 && height is > 0)
        ? Math.Round(width.Value * (double)height.Value / 1_000_000.0, 2)
        : null;

    double? solvedDiag = (cap.SolvedFovHorizontalDeg.HasValue && cap.SolvedFovVerticalDeg.HasValue &&
        double.IsFinite(cap.SolvedFovHorizontalDeg.Value) && double.IsFinite(cap.SolvedFovVerticalDeg.Value))
        ? Math.Round(Math.Sqrt(
            cap.SolvedFovHorizontalDeg.Value * cap.SolvedFovHorizontalDeg.Value +
            cap.SolvedFovVerticalDeg.Value * cap.SolvedFovVerticalDeg.Value), 4)
        : null;

    double? pixelScale = wcs.PixelScaleArcsec;
    double? rmsPixels = (cap.RmsErrorArcsec.HasValue && double.IsFinite(cap.RmsErrorArcsec.Value) && pixelScale is > 0)
        ? Math.Round(cap.RmsErrorArcsec.Value / pixelScale.Value, 3)
        : null;

    var (capturedAt, dateSource) = ImageMetadataExtractor.ResolveCaptureDate(
        cap.TimestampUtc,
        img.ExifCaptureTime,
        cap.ImageFileName,
        cap.CreatedUtc);

    dto.FileFormat = img.FileFormat;
    dto.FileSizeBytes = img.FileSizeBytes;
    dto.ImageWidth = width;
    dto.ImageHeight = height;
    dto.Megapixels = megapixels;
    dto.BitsPerSample = img.BitsPerSample;
    dto.FNumber = img.FNumber;
    dto.FocalLengthMm = img.FocalLengthMm;
    dto.FocalLength35mm = img.FocalLength35mm;
    dto.Software = img.Software;
    dto.CapturedAt = capturedAt;
    dto.DateSource = dateSource;
    dto.AzimuthTrueDeg = cap.AzimuthTrueDeg;
    dto.AltitudeDeg = cap.AltitudeDeg;
    dto.RollDeg = cap.RollDeg;
    dto.TelemetryFovHorizontalDeg = cap.FovHorizontalDeg;
    dto.TelemetryFovVerticalDeg = cap.FovVerticalDeg;
    dto.SolvedDiagonalDeg = solvedDiag;
    dto.SkyAreaSqDeg = wcs.SkyAreaSqDeg ?? ComputeSkyAreaSqDeg(cap);
    dto.PixelScaleArcsec = pixelScale;
    dto.RmsErrorPixels = rmsPixels;
    dto.WcsProjection = wcs.WcsProjection;
    dto.SipOrder = wcs.SipOrder;
    dto.WcsImageWidth = wcs.ImageWidth;
    dto.WcsImageHeight = wcs.ImageHeight;
    dto.CrpixX = wcs.CrpixX;
    dto.CrpixY = wcs.CrpixY;
    dto.CdMatrix = wcs.CdMatrix;
    dto.ASip = wcs.ASip;
    dto.BSip = wcs.BSip;
    dto.SipNorm = wcs.SipNorm;
}

static CaptureListItemDto BuildCaptureListItemDto(CaptureRecord cap, CachedTechnicalMeta cached, bool isAdmin)
{
    var dto = new CaptureListItemDto
    {
        CaptureId = cap.CaptureId,
        CreatedUtc = cap.CreatedUtc,
        Status = cap.Status,
        ErrorMessage = isAdmin ? cap.ErrorMessage : null,
        IsBlindSolve = cap.IsBlindSolve,
        SolveMode = cap.SolveMode,
        ImageFileName = cap.ImageFileName,
        PreviewFileName = cap.PreviewFileName,
        HasTelemetry = cap.HasTelemetry,
        TimestampUtc = cap.TimestampUtc,
        DeviceModel = cap.DeviceModel ?? cached.ImageMeta.DeviceModel,
        FrameCount = cap.FrameCount,
        SingleExposureSec = cap.SingleExposureSec,
        TotalIntegrationSec = cap.TotalIntegrationSec,
        ExposureSource = cap.ExposureSource,
        Iso = cap.Iso ?? cached.ImageMeta.Iso,
        SolvedRaDeg = cap.SolvedRaDeg,
        SolvedDecDeg = cap.SolvedDecDeg,
        SolvedFovHorizontalDeg = cap.SolvedFovHorizontalDeg,
        SolvedFovVerticalDeg = cap.SolvedFovVerticalDeg,
        SolvedRotationDeg = cap.SolvedRotationDeg,
        RmsErrorArcsec = cap.RmsErrorArcsec,
        MatchedStars = cap.MatchedStars,
        FootprintJson = cap.FootprintJson,
        LayerOrder = isAdmin ? cap.LayerOrder : 0,
        Opacity = isAdmin ? cap.Opacity : 1.0,
        IsVisible = isAdmin ? cap.IsVisible : true,
        FeatherPct = isAdmin ? cap.FeatherPct : 8.0
    };
    PopulateTechnicalMeta(dto, cap, cached);
    return dto;
}

app.MapGet("/api/captures", async (HttpContext ctx, ObservatoryDbContext db, AdminAuthService auth) =>
{
    bool isAdmin = auth.IsAdmin(ctx);
    var records = isAdmin
        ? await db.Captures
            .OrderByDescending(c => c.LayerOrder)
            .ThenByDescending(c => c.CreatedUtc)
            .ToListAsync()
        : await db.Captures
            .Where(c => c.Status == "COMPLETED" && c.IsVisible)
            .OrderByDescending(c => c.CreatedUtc)
            .ToListAsync();

    var result = new List<CaptureListItemDto>(records.Count);
    foreach (var cap in records)
    {
        var meta = await GetTechnicalMetaAsync(cap);
        result.Add(BuildCaptureListItemDto(cap, meta, isAdmin));
    }
    return Results.Ok(result);
});

static double AngularSepDeg(double ra1, double dec1, double ra2, double dec2)
{
    double r1 = ra1 * Math.PI / 180.0, d1 = dec1 * Math.PI / 180.0;
    double r2 = ra2 * Math.PI / 180.0, d2 = dec2 * Math.PI / 180.0;
    double dot = Math.Sin(d1) * Math.Sin(d2) + Math.Cos(d1) * Math.Cos(d2) * Math.Cos(r1 - r2);
    return Math.Acos(Math.Clamp(dot, -1.0, 1.0)) * 180.0 / Math.PI;
}

static bool PointInPolygon2D(double px, double py, List<(double X, double Y)> poly)
{
    bool inside = false;
    int n = poly.Count;
    for (int i = 0, j = n - 1; i < n; j = i++)
    {
        var (xi, yi) = poly[i];
        var (xj, yj) = poly[j];
        if (((yi > py) != (yj > py)) && (px < (xj - xi) * (py - yi) / ((yj - yi) + 1e-12) + xi))
            inside = !inside;
    }
    return inside;
}

static List<(double X, double Y)>? ProjectFootprintGnomonic(string? footprintJson, double cRaDeg, double cDecDeg)
{
    if (string.IsNullOrWhiteSpace(footprintJson)) return null;
    try
    {
        var raw = JsonSerializer.Deserialize<List<List<double>>>(footprintJson);
        if (raw is null || raw.Count < 3) return null;
        double r0 = cRaDeg * Math.PI / 180.0, d0 = cDecDeg * Math.PI / 180.0;
        double sd0 = Math.Sin(d0), cd0 = Math.Cos(d0);
        var pts = new List<(double X, double Y)>(raw.Count);
        foreach (var pt in raw)
        {
            if (pt.Count < 2) continue;
            double r = pt[0] * Math.PI / 180.0, d = pt[1] * Math.PI / 180.0;
            double sd = Math.Sin(d), cd = Math.Cos(d), dr = r - r0;
            double cosC = sd0 * sd + cd0 * cd * Math.Cos(dr);
            if (cosC <= 0.05) return null;
            double x = (cd * Math.Sin(dr)) / cosC;
            double y = (cd0 * sd - sd0 * cd * Math.Cos(dr)) / cosC;
            pts.Add((x, y));
        }
        return pts.Count >= 3 ? pts : null;
    }
    catch
    {
        return null;
    }
}

static string CanonicalPairKey(string idA, string idB)
{
    var a = idA.Trim();
    var b = idB.Trim();
    return string.CompareOrdinal(a, b) <= 0 ? $"{a}|{b}" : $"{b}|{a}";
}

static List<(string PairKey, string IdA, string IdB)> ParseCanonicalPairs(
    IEnumerable<string>? pairKeys,
    IEnumerable<OverlapPairKeyItemDto>? pairs)
{
    var result = new Dictionary<string, (string PairKey, string IdA, string IdB)>(StringComparer.Ordinal);
    if (pairKeys is not null)
    {
        foreach (var raw in pairKeys)
        {
            if (string.IsNullOrWhiteSpace(raw)) continue;
            var parts = raw.Split('|', 2, StringSplitOptions.TrimEntries);
            if (parts.Length != 2 || string.IsNullOrWhiteSpace(parts[0]) || string.IsNullOrWhiteSpace(parts[1]) || parts[0] == parts[1])
                continue;
            var key = CanonicalPairKey(parts[0], parts[1]);
            var sorted = key.Split('|', 2);
            result[key] = (key, sorted[0], sorted[1]);
        }
    }
    if (pairs is not null)
    {
        foreach (var p in pairs)
        {
            if (p is null || string.IsNullOrWhiteSpace(p.CaptureIdA) || string.IsNullOrWhiteSpace(p.CaptureIdB))
                continue;
            var a = p.CaptureIdA.Trim();
            var b = p.CaptureIdB.Trim();
            if (a == b) continue;
            var key = CanonicalPairKey(a, b);
            var sorted = key.Split('|', 2);
            result[key] = (key, sorted[0], sorted[1]);
        }
    }
    return result.Values.ToList();
}

static async Task<int> UpsertResolvedPairsAsync(
    ObservatoryDbContext db,
    List<(string PairKey, string IdA, string IdB)> items)
{
    if (items.Count == 0) return 0;
    var keys = items.Select(x => x.PairKey).ToList();
    var existing = await db.ResolvedOverlaps
        .Where(r => keys.Contains(r.PairKey))
        .ToDictionaryAsync(r => r.PairKey);

    var now = DateTime.UtcNow;
    int addedOrUpdated = 0;
    foreach (var (pairKey, idA, idB) in items)
    {
        if (existing.TryGetValue(pairKey, out var rec))
        {
            rec.ResolvedUtc = now;
        }
        else
        {
            db.ResolvedOverlaps.Add(new ResolvedOverlapRecord
            {
                PairKey = pairKey,
                CaptureIdA = idA,
                CaptureIdB = idB,
                ResolvedUtc = now
            });
        }
        addedOrUpdated++;
    }
    return addedOrUpdated;
}

app.MapGet("/api/captures/overlaps", async (ObservatoryDbContext db, PythonEngineClient pyClient) =>
{
    var resolvedSet = new HashSet<string>(
        await db.ResolvedOverlaps.Select(r => r.PairKey).ToListAsync(),
        StringComparer.Ordinal);

    var pyResult = await pyClient.GetOverlapsAsync();
    if (pyResult.HasValue && pyResult.Value.ValueKind == JsonValueKind.Object)
    {
        var root = pyResult.Value;
        var pairsEl = root.TryGetProperty("pairs", out var pEl) && pEl.ValueKind == JsonValueKind.Array
            ? pEl
            : default;
        var groupsEl = root.TryGetProperty("groups", out var gEl) && gEl.ValueKind == JsonValueKind.Array
            ? gEl
            : default;
        var source = root.TryGetProperty("source", out var sEl) && sEl.ValueKind == JsonValueKind.String
            ? sEl.GetString()
            : "wcs_exact";

        int totalPairs = 0;
        var activeResolvedKeys = new List<string>();
        if (pairsEl.ValueKind == JsonValueKind.Array)
        {
            foreach (var pair in pairsEl.EnumerateArray())
            {
                totalPairs++;
                var idA = pair.TryGetProperty("captureIdA", out var aProp) ? aProp.GetString() : null;
                var idB = pair.TryGetProperty("captureIdB", out var bProp) ? bProp.GetString() : null;
                if (!string.IsNullOrWhiteSpace(idA) && !string.IsNullOrWhiteSpace(idB))
                {
                    var key = CanonicalPairKey(idA, idB);
                    if (resolvedSet.Contains(key)) activeResolvedKeys.Add(key);
                }
            }
        }

        return Results.Ok(new
        {
            pairs = pairsEl.ValueKind == JsonValueKind.Array ? (object)pairsEl : Array.Empty<object>(),
            groups = groupsEl.ValueKind == JsonValueKind.Array ? (object)groupsEl : Array.Empty<object>(),
            source,
            resolvedPairKeys = activeResolvedKeys,
            resolvedCount = activeResolvedKeys.Count,
            pendingCount = Math.Max(0, totalPairs - activeResolvedKeys.Count)
        });
    }

    // Fallback: compute spherical overlaps directly from solved footprints in SQLite
    var caps = await db.Captures
        .Where(c => c.Status == "COMPLETED" && c.SolvedRaDeg != null && c.SolvedDecDeg != null && c.FootprintJson != null)
        .OrderByDescending(c => c.LayerOrder)
        .ThenByDescending(c => c.CreatedUtc)
        .ToListAsync();

    var pairs = new List<object>();
    var fallbackResolvedKeys = new List<string>();
    var adj = caps.ToDictionary(c => c.CaptureId, _ => new HashSet<string>());

    for (int i = 0; i < caps.Count; i++)
    {
        for (int j = i + 1; j < caps.Count; j++)
        {
            var a = caps[i];
            var b = caps[j];
            double raA = a.SolvedRaDeg!.Value, decA = a.SolvedDecDeg!.Value;
            double raB = b.SolvedRaDeg!.Value, decB = b.SolvedDecDeg!.Value;
            double radA = 0.5 * Math.Sqrt(Math.Pow(a.SolvedFovHorizontalDeg ?? 60, 2) + Math.Pow(a.SolvedFovVerticalDeg ?? 45, 2));
            double radB = 0.5 * Math.Sqrt(Math.Pow(b.SolvedFovHorizontalDeg ?? 60, 2) + Math.Pow(b.SolvedFovVerticalDeg ?? 45, 2));
            if (AngularSepDeg(raA, decA, raB, decB) > radA + radB + 4.0) continue;

            // Midpoint unit vector on sphere
            double r1 = raA * Math.PI / 180.0, d1 = decA * Math.PI / 180.0;
            double r2 = raB * Math.PI / 180.0, d2 = decB * Math.PI / 180.0;
            double mx = Math.Cos(d1) * Math.Cos(r1) + Math.Cos(d2) * Math.Cos(r2);
            double my = Math.Cos(d1) * Math.Sin(r1) + Math.Cos(d2) * Math.Sin(r2);
            double mz = Math.Sin(d1) + Math.Sin(d2);
            double mLen = Math.Sqrt(mx * mx + my * my + mz * mz);
            if (mLen < 1e-6) continue;
            double cRa = ((Math.Atan2(my, mx) * 180.0 / Math.PI) % 360.0 + 360.0) % 360.0;
            double cDec = Math.Asin(Math.Clamp(mz / mLen, -1.0, 1.0)) * 180.0 / Math.PI;

            var polyA = ProjectFootprintGnomonic(a.FootprintJson, cRa, cDec);
            var polyB = ProjectFootprintGnomonic(b.FootprintJson, cRa, cDec);
            if (polyA is null || polyB is null) continue;

            double minX = Math.Min(polyA.Min(p => p.X), polyB.Min(p => p.X));
            double maxX = Math.Max(polyA.Max(p => p.X), polyB.Max(p => p.X));
            double minY = Math.Min(polyA.Min(p => p.Y), polyB.Min(p => p.Y));
            double maxY = Math.Max(polyA.Max(p => p.Y), polyB.Max(p => p.Y));

            const int gridN = 24;
            int cntA = 0, cntB = 0, cntBoth = 0;
            for (int gy = 0; gy < gridN; gy++)
            {
                double py = minY + (maxY - minY) * (gy + 0.5) / gridN;
                for (int gx = 0; gx < gridN; gx++)
                {
                    double px = minX + (maxX - minX) * (gx + 0.5) / gridN;
                    bool inA = PointInPolygon2D(px, py, polyA);
                    bool inB = PointInPolygon2D(px, py, polyB);
                    if (inA) cntA++;
                    if (inB) cntB++;
                    if (inA && inB) cntBoth++;
                }
            }
            if (cntBoth == 0 || cntA == 0 || cntB == 0) continue;

            double pctA = Math.Round(100.0 * cntBoth / cntA, 1);
            double pctB = Math.Round(100.0 * cntBoth / cntB, 1);
            if (Math.Max(pctA, pctB) < 1.0) continue;

            adj[a.CaptureId].Add(b.CaptureId);
            adj[b.CaptureId].Add(a.CaptureId);
            var fbKey = CanonicalPairKey(a.CaptureId, b.CaptureId);
            if (resolvedSet.Contains(fbKey)) fallbackResolvedKeys.Add(fbKey);
            pairs.Add(new
            {
                captureIdA = a.CaptureId,
                captureIdB = b.CaptureId,
                overlapPctOfA = pctA,
                overlapPctOfB = pctB,
                maxOverlapPct = Math.Max(pctA, pctB),
                overlapCenterRa = Math.Round(cRa, 4),
                overlapCenterDec = Math.Round(cDec, 4),
                combinedFovDeg = Math.Round(Math.Min(140.0, AngularSepDeg(raA, decA, raB, decB) + Math.Max(radA, radB) * 2.0), 2)
            });
        }
    }

    var visited = new HashSet<string>();
    var groups = new List<object>();
    int groupIdx = 1;
    foreach (var cap in caps)
    {
        if (visited.Contains(cap.CaptureId) || adj[cap.CaptureId].Count == 0) continue;
        var comp = new List<string>();
        var queue = new Queue<string>();
        queue.Enqueue(cap.CaptureId);
        visited.Add(cap.CaptureId);
        while (queue.Count > 0)
        {
            var cur = queue.Dequeue();
            comp.Add(cur);
            foreach (var nb in adj[cur])
            {
                if (visited.Add(nb)) queue.Enqueue(nb);
            }
        }
        groups.Add(new { groupId = groupIdx++, captureIds = comp });
    }

    return Results.Ok(new
    {
        pairs,
        groups,
        source = "footprint_fallback",
        resolvedPairKeys = fallbackResolvedKeys,
        resolvedCount = fallbackResolvedKeys.Count,
        pendingCount = Math.Max(0, pairs.Count - fallbackResolvedKeys.Count)
    });
}).WithMetadata(new RequireAdminMetadata());

app.MapPost("/api/captures/overlaps/resolve", async (
    OverlapResolutionRequestDto req,
    ObservatoryDbContext db) =>
{
    var parsed = ParseCanonicalPairs(req.PairKeys, req.Pairs);
    if (parsed.Count == 0)
        return Results.BadRequest(new { error = "Nenhuma combinação válida informada." });

    int count = await UpsertResolvedPairsAsync(db, parsed);
    await db.SaveChangesAsync();
    int totalResolved = await db.ResolvedOverlaps.CountAsync();
    return Results.Ok(new
    {
        resolved = count,
        pairKeys = parsed.Select(x => x.PairKey).ToList(),
        totalResolved
    });
}).WithMetadata(new RequireAdminMetadata());

app.MapPost("/api/captures/overlaps/unresolve", async (
    OverlapResolutionRequestDto req,
    ObservatoryDbContext db) =>
{
    var parsed = ParseCanonicalPairs(req.PairKeys, req.Pairs);
    if (parsed.Count == 0)
        return Results.BadRequest(new { error = "Nenhuma combinação válida informada." });

    var keys = parsed.Select(x => x.PairKey).ToList();
    var toRemove = await db.ResolvedOverlaps.Where(r => keys.Contains(r.PairKey)).ToListAsync();
    if (toRemove.Count > 0)
    {
        db.ResolvedOverlaps.RemoveRange(toRemove);
        await db.SaveChangesAsync();
    }
    int totalResolved = await db.ResolvedOverlaps.CountAsync();
    return Results.Ok(new
    {
        unresolved = toRemove.Count,
        pairKeys = toRemove.Select(r => r.PairKey).ToList(),
        totalResolved
    });
}).WithMetadata(new RequireAdminMetadata());

app.MapPut("/api/captures/layers", async (
    UpdateCaptureLayersRequestDto req,
    ObservatoryDbContext db,
    PythonEngineClient pyClient) =>
{
    if (req.Layers is null || req.Layers.Count == 0)
        return Results.BadRequest(new { error = "Nenhuma camada informada." });

    var ids = req.Layers.Select(l => l.CaptureId).Where(id => !string.IsNullOrWhiteSpace(id)).Distinct().ToList();
    var records = await db.Captures.Where(c => ids.Contains(c.CaptureId)).ToDictionaryAsync(c => c.CaptureId);

    int updated = 0;
    foreach (var item in req.Layers)
    {
        if (string.IsNullOrWhiteSpace(item.CaptureId) || !records.TryGetValue(item.CaptureId, out var cap))
            continue;

        if (item.LayerOrder.HasValue)
            cap.LayerOrder = item.LayerOrder.Value;
        if (item.Opacity.HasValue)
            cap.Opacity = Math.Clamp(item.Opacity.Value, 0.0, 1.0);
        if (item.IsVisible.HasValue)
            cap.IsVisible = item.IsVisible.Value;
        if (item.FeatherPct.HasValue)
            cap.FeatherPct = Math.Clamp(item.FeatherPct.Value, 0.0, 30.0);

        updated++;
    }

    int resolvedCount = 0;
    if (req.ResolvePairKeys is not null && req.ResolvePairKeys.Count > 0)
    {
        var parsedPairs = ParseCanonicalPairs(req.ResolvePairKeys, null);
        resolvedCount = await UpsertResolvedPairsAsync(db, parsedPairs);
    }

    await db.SaveChangesAsync();

    bool reprocessing = false;
    int reprocessJobId = 0;
    ReprocessStatusDto? reprocessStatus = null;
    if (req.Reprocess && updated > 0)
    {
        var (ok, jobId, _, _, status) = await pyClient.TriggerMosaicReprocessDetailedAsync();
        reprocessing = ok;
        reprocessJobId = jobId;
        reprocessStatus = status;
    }

    return Results.Ok(new { updated, resolvedOverlaps = resolvedCount, reprocessing, reprocessJobId, reprocessStatus });
}).WithMetadata(new RequireAdminMetadata());

app.MapGet("/api/captures/{id}", async (string id, HttpContext ctx, ObservatoryDbContext db, AdminAuthService auth) =>
{
    if (!IsSafeCaptureId(id)) return Results.BadRequest(new { error = "Identificador de captura inválido." });
    var cap = await db.Captures.FindAsync(id);
    if (cap is null) return Results.NotFound();

    bool isAdmin = auth.IsAdmin(ctx);
    if (!isAdmin && (cap.Status != "COMPLETED" || !cap.IsVisible))
        return Results.NotFound();

    var cached = await GetTechnicalMetaAsync(cap);

    if (!isAdmin)
    {
        var pubDto = new CapturePublicDetailDto
        {
            CaptureId = cap.CaptureId,
            CreatedUtc = cap.CreatedUtc,
            Status = cap.Status,
            IsBlindSolve = cap.IsBlindSolve,
            SolveMode = cap.SolveMode,
            ImageFileName = cap.ImageFileName,
            PreviewFileName = cap.PreviewFileName,
            HasTelemetry = cap.HasTelemetry,
            TimestampUtc = cap.TimestampUtc,
            DeviceModel = cap.DeviceModel ?? cached.ImageMeta.DeviceModel,
            FovHorizontalDeg = cap.FovHorizontalDeg,
            FovVerticalDeg = cap.FovVerticalDeg,
            FrameCount = cap.FrameCount,
            SingleExposureSec = cap.SingleExposureSec,
            TotalIntegrationSec = cap.TotalIntegrationSec,
            Iso = cap.Iso ?? cached.ImageMeta.Iso,
            ExposureSource = cap.ExposureSource,
            SolvedRaDeg = cap.SolvedRaDeg,
            SolvedDecDeg = cap.SolvedDecDeg,
            SolvedFovHorizontalDeg = cap.SolvedFovHorizontalDeg,
            SolvedFovVerticalDeg = cap.SolvedFovVerticalDeg,
            SolvedRotationDeg = cap.SolvedRotationDeg,
            RmsErrorArcsec = cap.RmsErrorArcsec,
            MatchedStars = cap.MatchedStars,
            FootprintJson = cap.FootprintJson,
            IsVisible = true
        };
        PopulateTechnicalMeta(pubDto, cap, cached);
        return Results.Ok(pubDto);
    }

    var adminDto = new CaptureAdminDetailDto
    {
        CaptureId = cap.CaptureId,
        CreatedUtc = cap.CreatedUtc,
        Status = cap.Status,
        ErrorMessage = cap.ErrorMessage,
        IsBlindSolve = cap.IsBlindSolve,
        SolveMode = cap.SolveMode,
        ImageFileName = cap.ImageFileName,
        PreviewFileName = cap.PreviewFileName,
        HasTelemetry = cap.HasTelemetry,
        TelemetryJson = cap.TelemetryJson,
        TimestampUtc = cap.TimestampUtc,
        DeviceModel = cap.DeviceModel ?? cached.ImageMeta.DeviceModel,
        Latitude = cap.Latitude,
        Longitude = cap.Longitude,
        AltitudeM = cap.AltitudeM,
        FovHorizontalDeg = cap.FovHorizontalDeg,
        FovVerticalDeg = cap.FovVerticalDeg,
        FrameCount = cap.FrameCount,
        SingleExposureSec = cap.SingleExposureSec,
        TotalIntegrationSec = cap.TotalIntegrationSec,
        Iso = cap.Iso ?? cached.ImageMeta.Iso,
        ExposureSource = cap.ExposureSource,
        SolvedRaDeg = cap.SolvedRaDeg,
        SolvedDecDeg = cap.SolvedDecDeg,
        SolvedFovHorizontalDeg = cap.SolvedFovHorizontalDeg,
        SolvedFovVerticalDeg = cap.SolvedFovVerticalDeg,
        SolvedRotationDeg = cap.SolvedRotationDeg,
        RmsErrorArcsec = cap.RmsErrorArcsec,
        MatchedStars = cap.MatchedStars,
        FootprintJson = cap.FootprintJson,
        WcsJsonPath = cap.WcsJsonPath,
        LayerOrder = cap.LayerOrder,
        Opacity = cap.Opacity,
        IsVisible = cap.IsVisible,
        FeatherPct = cap.FeatherPct
    };
    PopulateTechnicalMeta(adminDto, cap, cached);
    return Results.Ok(adminDto);
});

static async Task<byte[]?> TryReadAllBytesSharedAsync(string path)
{
    try
    {
        if (!File.Exists(path)) return null;
        await using var fs = new FileStream(
            path,
            FileMode.Open,
            FileAccess.Read,
            FileShare.ReadWrite | FileShare.Delete,
            bufferSize: 16384,
            useAsync: true);
        using var ms = new MemoryStream((int)Math.Min(fs.Length, 4 * 1024 * 1024));
        await fs.CopyToAsync(ms);
        return ms.ToArray();
    }
    catch (IOException)
    {
        return null;
    }
    catch (UnauthorizedAccessException)
    {
        return null;
    }
}

static async Task<string?> TryReadAllTextSharedAsync(string path)
{
    var bytes = await TryReadAllBytesSharedAsync(path);
    return bytes is null ? null : System.Text.Encoding.UTF8.GetString(bytes);
}

static async Task SafeDeleteDirectoryAsync(string path)
{
    for (int attempt = 0; attempt < 5; attempt++)
    {
        try
        {
            if (Directory.Exists(path))
                Directory.Delete(path, true);
            return;
        }
        catch (IOException) when (attempt < 4)
        {
            await Task.Delay(50 * (attempt + 1));
        }
        catch (UnauthorizedAccessException) when (attempt < 4)
        {
            await Task.Delay(50 * (attempt + 1));
        }
        catch
        {
            return;
        }
    }
}

async Task DeleteCaptureArtifactsAsync(
    IEnumerable<string> captureIds,
    DuplicateCaptureService dupService)
{
    var idList = captureIds.Distinct(StringComparer.Ordinal).ToList();
    if (idList.Count == 0) return;

    await Parallel.ForEachAsync(
        idList,
        new ParallelOptions { MaxDegreeOfParallelism = 8 },
        async (id, ct) =>
        {
            if (TryResolveChildPath(capturesDirFull, id, out var dir))
            {
                await SafeDeleteDirectoryAsync(dir);
            }

            if (TryResolveChildPath(solvedDirFull, $"{id}_wcs.json", out var wcsFile))
            {
                try
                {
                    if (File.Exists(wcsFile)) File.Delete(wcsFile);
                }
                catch { }
            }

            technicalMetaCache.TryRemove(id, out _);
            dupService.RemoveFromCache(id);
        });
}

app.MapGet("/api/captures/duplicates", async (
    string? mode,
    ObservatoryDbContext db,
    PythonEngineClient pyClient,
    DuplicateCaptureService dupService) =>
{
    var normalizedMode = string.Equals(mode?.Trim(), "pixel", StringComparison.OrdinalIgnoreCase)
        ? "pixel"
        : "exact";

    var records = await db.Captures
        .OrderByDescending(c => c.LayerOrder)
        .ThenByDescending(c => c.CreatedUtc)
        .ToListAsync();

    var dtos = new List<CaptureListItemDto>(records.Count);
    foreach (var cap in records)
    {
        var meta = await GetTechnicalMetaAsync(cap);
        dtos.Add(BuildCaptureListItemDto(cap, meta, isAdmin: true));
    }

    var pixelHashes = normalizedMode == "pixel" && records.Count > 1
        ? await pyClient.GetPixelHashesAsync()
        : null;

    var scanResult = dupService.ScanDuplicates(dtos, capturesDir, pixelHashes, normalizedMode);
    return Results.Ok(scanResult);
}).WithMetadata(new RequireAdminMetadata());

app.MapPost("/api/captures/delete-batch", async (
    BatchDeleteCapturesRequestDto req,
    ObservatoryDbContext db,
    PythonEngineClient pyClient,
    DuplicateCaptureService dupService) =>
{
    if (req.CaptureIds is null || req.CaptureIds.Count == 0)
        return Results.BadRequest(new { error = "Nenhuma captura informada para exclusão." });

    var validIds = req.CaptureIds
        .Where(IsSafeCaptureId)
        .Distinct(StringComparer.Ordinal)
        .ToList();

    if (validIds.Count == 0)
        return Results.BadRequest(new { error = "Nenhum identificador válido informado." });

    var toDelete = new List<CaptureRecord>();
    foreach (var chunk in validIds.Chunk(400))
    {
        var chunkList = chunk.ToList();
        var found = await db.Captures
            .Where(c => chunkList.Contains(c.CaptureId))
            .ToListAsync();
        toDelete.AddRange(found);
    }

    if (toDelete.Count == 0)
        return Results.Ok(new { deletedCount = 0, deletedIds = Array.Empty<string>(), reprocessing = false });

    bool hadVisibleCompleted = toDelete.Any(c => c.Status == "COMPLETED" && c.IsVisible);
    var deletedIds = toDelete.Select(c => c.CaptureId).ToList();

    db.Captures.RemoveRange(toDelete);

    foreach (var chunk in deletedIds.Chunk(400))
    {
        var chunkList = chunk.ToList();
        var relatedResolved = await db.ResolvedOverlaps
            .Where(r => chunkList.Contains(r.CaptureIdA) || chunkList.Contains(r.CaptureIdB))
            .ToListAsync();
        if (relatedResolved.Count > 0)
        {
            db.ResolvedOverlaps.RemoveRange(relatedResolved);
        }
    }

    await db.SaveChangesAsync();

    await DeleteCaptureArtifactsAsync(deletedIds, dupService);

    bool reprocessing = false;
    int reprocessJobId = 0;
    ReprocessStatusDto? reprocessStatus = null;
    if (req.Reprocess && hadVisibleCompleted)
    {
        var (ok, jobId, _, _, status) = await pyClient.TriggerMosaicReprocessDetailedAsync();
        reprocessing = ok;
        reprocessJobId = jobId;
        reprocessStatus = status;
    }

    return Results.Ok(new
    {
        deletedCount = deletedIds.Count,
        deletedIds,
        hadVisibleCompleted,
        reprocessing,
        reprocessJobId,
        reprocessStatus
    });
}).WithMetadata(new RequireAdminMetadata());

app.MapDelete("/api/captures/{id}", async (string id, ObservatoryDbContext db, DuplicateCaptureService dupService) =>
{
    if (!IsSafeCaptureId(id))
        return Results.BadRequest(new { error = "Identificador de captura inválido." });

    var cap = await db.Captures.FindAsync(id);
    if (cap is null) return Results.NotFound();

    db.Captures.Remove(cap);
    var relatedResolved = await db.ResolvedOverlaps
        .Where(r => r.CaptureIdA == id || r.CaptureIdB == id)
        .ToListAsync();
    if (relatedResolved.Count > 0)
    {
        db.ResolvedOverlaps.RemoveRange(relatedResolved);
    }
    await db.SaveChangesAsync();

    if (TryResolveChildPath(capturesDirFull, id, out var dir))
    {
        await SafeDeleteDirectoryAsync(dir);
    }

    if (TryResolveChildPath(solvedDirFull, $"{id}_wcs.json", out var wcsFile))
    {
        try
        {
            if (File.Exists(wcsFile)) File.Delete(wcsFile);
        }
        catch { }
    }

    technicalMetaCache.TryRemove(id, out _);
    dupService.RemoveFromCache(id);

    return Results.Ok(new { deleted = id });
}).WithMetadata(new RequireAdminMetadata());

app.MapPost("/api/internal/captures/{id}/status", async (
    string id,
    StatusUpdateWebhookDto dto,
    ObservatoryDbContext db) =>
{
    if (!IsSafeCaptureId(id)) return Results.BadRequest();
    var cap = await db.Captures.FindAsync(id);
    if (cap is null) return Results.NotFound();

    if (!string.IsNullOrWhiteSpace(dto.Status))
    {
        cap.Status = dto.Status;
        if (dto.Status is "SOLVING_WCS" or "BLENDING_MOSAIC" or "GENERATING_TILES" or "COMPLETED" &&
            string.IsNullOrWhiteSpace(dto.ErrorMessage))
        {
            cap.ErrorMessage = null;
        }
    }
    if (dto.ErrorMessage is not null)
    {
        cap.ErrorMessage = string.IsNullOrWhiteSpace(dto.ErrorMessage) ? null : dto.ErrorMessage;
    }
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
    if (string.IsNullOrWhiteSpace(cap.ExposureSource) || cap.ExposureSource == "NONE")
    {
        if (dto.TotalIntegrationSec.HasValue && double.IsFinite(dto.TotalIntegrationSec.Value) && dto.TotalIntegrationSec.Value > 0)
        {
            cap.TotalIntegrationSec = dto.TotalIntegrationSec.Value;
            if (dto.SingleExposureSec.HasValue && double.IsFinite(dto.SingleExposureSec.Value) && dto.SingleExposureSec.Value > 0)
                cap.SingleExposureSec = dto.SingleExposureSec.Value;
            cap.ExposureSource = !string.IsNullOrWhiteSpace(dto.ExposureSource) ? dto.ExposureSource : "EXIF";
        }
        else if (!string.IsNullOrWhiteSpace(dto.ExposureSource) && string.IsNullOrWhiteSpace(cap.ExposureSource))
        {
            cap.ExposureSource = dto.ExposureSource;
        }
    }
    if (!cap.Iso.HasValue && dto.Iso.HasValue && dto.Iso.Value > 0) cap.Iso = dto.Iso.Value;
    if (string.IsNullOrWhiteSpace(cap.DeviceModel) && !string.IsNullOrWhiteSpace(dto.DeviceModel)) cap.DeviceModel = dto.DeviceModel;

    await db.SaveChangesAsync();
    return Results.Ok(new { updated = id, status = cap.Status });
}).WithMetadata(new RequireLoopbackMetadata());

app.MapGet("/api/observatory/stats", async (
    HttpContext ctx,
    ObservatoryDbContext db,
    PythonEngineClient pyClient,
    AdminAuthService auth) =>
{
    bool isAdmin = auth.IsAdmin(ctx);

    double coveragePct = 0.0;
    double coverageSqDeg = 0.0;
    int activeChunks = 0;
    long mosaicVersion = 0;

    if (File.Exists(mosaicMetaPath))
    {
        try
        {
            mosaicVersion = new DateTimeOffset(File.GetLastWriteTimeUtc(mosaicMetaPath)).ToUnixTimeMilliseconds();
            var metaRaw = await TryReadAllTextSharedAsync(mosaicMetaPath);
            if (!string.IsNullOrWhiteSpace(metaRaw))
            {
                using var doc = JsonDocument.Parse(metaRaw);
                var r = doc.RootElement;
                if (r.TryGetProperty("sky_coverage_pct", out var p)) coveragePct = p.GetDouble();
                if (r.TryGetProperty("sky_coverage_sq_deg", out var s)) coverageSqDeg = s.GetDouble();
                if (r.TryGetProperty("active_chunks", out var a)) activeChunks = a.GetInt32();
                if (r.TryGetProperty("mosaic_version", out var v) && v.TryGetInt64(out var mv)) mosaicVersion = mv;
            }
        }
        catch { }
    }

    if (!isAdmin)
    {
        var completedPublic = await db.Captures
            .Where(c => c.Status == "COMPLETED" && c.IsVisible)
            .ToListAsync();

        return Results.Ok(new ObservatoryStatsDto
        {
            TotalCaptures = completedPublic.Count,
            CompletedCaptures = completedPublic.Count,
            ProcessingCaptures = 0,
            FailedCaptures = 0,
            TotalIntegrationSec = completedPublic
                .Where(c => c.TotalIntegrationSec.HasValue && double.IsFinite(c.TotalIntegrationSec.Value) && c.TotalIntegrationSec.Value > 0)
                .Sum(c => c.TotalIntegrationSec!.Value),
            WithExposureCaptures = completedPublic.Count(c =>
                c.TotalIntegrationSec.HasValue && double.IsFinite(c.TotalIntegrationSec.Value) && c.TotalIntegrationSec.Value > 0),
            MissingExposureCaptures = 0,
            SkyCoveragePct = coveragePct,
            SkyCoverageSqDeg = coverageSqDeg,
            ActiveChunks = activeChunks,
            MosaicVersion = mosaicVersion,
            PythonEngineOnline = true,
            EngineBusy = false,
            ActiveJob = null,
            Hardware = null,
            ReprocessStatus = null,
            LocalLanUrls = new List<string>()
        });
    }

    var all = await db.Captures.ToListAsync();
    var completed = all.Where(c => c.Status == "COMPLETED").ToList();
    var processing = all.Count(c =>
        c.Status is "PENDING" or "SOLVING_WCS" or "BLENDING_MOSAIC" or "GENERATING_TILES");
    var failed = all.Count(c => c.Status == "FAILED");

    var (pyOnline, engineBusy, activeJob, _, hwStatus, reprocessStatus) = await pyClient.GetEngineStatusWithHardwareAsync();

    return Results.Ok(new ObservatoryStatsDto
    {
        TotalCaptures = all.Count,
        CompletedCaptures = completed.Count,
        ProcessingCaptures = processing,
        FailedCaptures = failed,
        TotalIntegrationSec = completed
            .Where(c => c.TotalIntegrationSec.HasValue && double.IsFinite(c.TotalIntegrationSec.Value) && c.TotalIntegrationSec.Value > 0)
            .Sum(c => c.TotalIntegrationSec!.Value),
        WithExposureCaptures = completed.Count(c =>
            c.TotalIntegrationSec.HasValue && double.IsFinite(c.TotalIntegrationSec.Value) && c.TotalIntegrationSec.Value > 0),
        MissingExposureCaptures = completed.Count(c =>
            !c.TotalIntegrationSec.HasValue || !double.IsFinite(c.TotalIntegrationSec.Value) || c.TotalIntegrationSec.Value <= 0),
        SkyCoveragePct = coveragePct,
        SkyCoverageSqDeg = coverageSqDeg,
        ActiveChunks = activeChunks,
        MosaicVersion = mosaicVersion,
        PythonEngineOnline = pyOnline,
        EngineBusy = engineBusy,
        ActiveJob = activeJob,
        Hardware = hwStatus,
        ReprocessStatus = reprocessStatus,
        LocalLanUrls = GetLocalLanUrls(webPort, webScheme)
    });
});

app.MapGet("/api/observatory/overlays", async (HttpContext ctx, ObservatoryDbContext db, AdminAuthService auth) =>
{
    bool isAdmin = auth.IsAdmin(ctx);

    object? catalog = null;
    if (File.Exists(deepSkyJsonPath))
    {
        catalog = JsonSerializer.Deserialize<JsonElement>(await File.ReadAllTextAsync(deepSkyJsonPath));
    }

    var footprints = isAdmin
        ? await db.Captures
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
            .ToListAsync()
        : await db.Captures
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
            .ToListAsync();

    var activeChunks = new List<int[]>();
    if (Directory.Exists(mosaicChunksDir))
    {
        foreach (var file in Directory.EnumerateFiles(mosaicChunksDir, "stretched_*_*.png"))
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

app.MapPost("/api/mosaic/reprocess", async (PythonEngineClient pyClient) =>
{
    var (ok, jobId, queueSize, recoveredPending, reprocessStatus) = await pyClient.TriggerMosaicReprocessDetailedAsync();
    if (!ok)
    {
        return Results.Json(
            new { queued = false, error = "Motor científico Python offline ou indisponível." },
            statusCode: 503);
    }
    return Results.Accepted(value: new
    {
        queued = true,
        jobId,
        queueSize,
        recoveredPending,
        reprocessStatus
    });
}).WithMetadata(new RequireAdminMetadata());

app.MapGet("/api/captures/{id}/download", async (
    string id,
    HttpContext ctx,
    ObservatoryDbContext db,
    AdminAuthService auth) =>
{
    if (!IsSafeCaptureId(id))
        return Results.BadRequest(new { error = "Identificador de captura inválido." });

    var cap = await db.Captures.FindAsync(id);
    if (cap is null)
        return Results.NotFound();

    bool isAdmin = auth.IsAdmin(ctx);
    if (!isAdmin && (cap.Status != "COMPLETED" || !cap.IsVisible))
        return Results.NotFound();

    if (!TryResolveChildPath(capturesDirFull, id, out var capDir))
        return Results.BadRequest();

    var imgPath = FindCaptureImagePath(capDir, cap.ImageFileName);
    if (string.IsNullOrWhiteSpace(imgPath) || !File.Exists(imgPath))
        return Results.NotFound();

    var fileName = Path.GetFileName(imgPath);
    if (!contentTypeProvider.TryGetContentType(fileName, out var mimeType))
        mimeType = "application/octet-stream";

    return Results.File(imgPath, mimeType, fileDownloadName: fileName, enableRangeProcessing: true);
});

// DeepZoom manifest & seamless missing-tile dark-sky fallback (prevents 404 floods on unmapped sky)
app.MapGet("/mosaic_tiles/sky_mosaic.dzi", async (HttpResponse response) =>
{
    response.Headers.CacheControl = "no-cache, no-store, must-revalidate";
    var dziPath = Path.Combine(mosaicTilesDir, "sky_mosaic.dzi");
    var dziBytes = await TryReadAllBytesSharedAsync(dziPath);
    if (dziBytes is not null && dziBytes.Length > 0)
    {
        return Results.Bytes(dziBytes, "application/xml");
    }
    var fallbackXml =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
        "<Image xmlns=\"http://schemas.microsoft.com/deepzoom/2008\" Format=\"jpg\" Overlap=\"0\" TileSize=\"256\">\n" +
        "  <Size Width=\"16384\" Height=\"8192\"/>\n" +
        "</Image>\n";
    return Results.Content(fallbackXml, "application/xml");
});

app.MapGet("/mosaic_tiles/sky_mosaic_files/{level:int}/{fileName}", async (
    int level,
    string fileName,
    HttpResponse response,
    BlankTileProvider blankProvider) =>
{
    response.Headers.CacheControl = "no-cache, no-store, must-revalidate";
    if (fileName.Contains("..") || fileName.Contains('/') || fileName.Contains('\\'))
        return Results.BadRequest();

    var tilePath = Path.Combine(mosaicTilesDir, "sky_mosaic_files", level.ToString(), fileName);
    var tileBytes = await TryReadAllBytesSharedAsync(tilePath);
    if (tileBytes is not null && tileBytes.Length > 0)
    {
        return Results.Bytes(tileBytes, "image/jpeg");
    }
    return Results.Bytes(blankProvider.GetBlankTileBytes(), "image/jpeg");
});

// =====================================================================
// Planetary Observatory 3D APIs (Moon, Jupiter, Saturn, Mars)
// =====================================================================

static bool IsSupportedPlanetaryFile(IFormFile file)
{
    if (file.Length == 0) return false;
    var ext = Path.GetExtension(file.FileName);
    return ext.Equals(".tiff", StringComparison.OrdinalIgnoreCase)
        || ext.Equals(".tif", StringComparison.OrdinalIgnoreCase)
        || ext.Equals(".png", StringComparison.OrdinalIgnoreCase)
        || ext.Equals(".jpg", StringComparison.OrdinalIgnoreCase)
        || ext.Equals(".jpeg", StringComparison.OrdinalIgnoreCase)
        || ext.Equals(".webp", StringComparison.OrdinalIgnoreCase)
        || ext.Equals(".fit", StringComparison.OrdinalIgnoreCase)
        || ext.Equals(".fits", StringComparison.OrdinalIgnoreCase)
        || ext.Equals(".fts", StringComparison.OrdinalIgnoreCase);
}

static DateTime ParsePlanetaryUtcOrFallback(string? candidate, DateTime fallback)
{
    if (string.IsNullOrWhiteSpace(candidate)) return fallback;
    var s = candidate.Trim();
    if (DateTimeOffset.TryParse(s, System.Globalization.CultureInfo.InvariantCulture,
            System.Globalization.DateTimeStyles.AssumeUniversal | System.Globalization.DateTimeStyles.AdjustToUniversal,
            out var dto))
    {
        return dto.UtcDateTime;
    }
    return fallback;
}

app.MapGet("/api/bodies", async (ObservatoryDbContext db) =>
{
    var bodies = await db.CelestialBodies.OrderBy(b => b.Id == "moon" ? 0 : b.Id == "mars" ? 1 : b.Id == "jupiter" ? 2 : 3).ToListAsync();
    var captureStats = await db.PlanetaryCaptures
        .GroupBy(c => c.BodyId)
        .Select(g => new
        {
            BodyId = g.Key,
            Total = g.Count(),
            Completed = g.Count(x => x.Status == "Completed"),
            Processing = g.Count(x => x.Status == "Pending" || x.Status == "Processing"),
            Failed = g.Count(x => x.Status == "Failed")
        })
        .ToDictionaryAsync(x => x.BodyId, StringComparer.OrdinalIgnoreCase);

    var result = bodies.Select(b =>
    {
        var bDir = Path.Combine(bodiesDir, b.Id);
        bool hasMosaic = File.Exists(Path.Combine(bDir, "mosaic_albedo.png"));
        bool hasRef = File.Exists(Path.Combine(bDir, "reference_albedo.png"));
        bool hasBump = File.Exists(Path.Combine(bDir, "reference_bump.png"));
        bool hasCoverage = File.Exists(Path.Combine(bDir, "coverage_mask.png"));
        captureStats.TryGetValue(b.Id, out var st);

        return new
        {
            b.Id,
            b.Name,
            b.Type,
            b.RadiusKm,
            MosaicTextureUrl = hasMosaic ? (b.MosaicTextureUrl ?? $"/bodies_data/{b.Id}/mosaic_albedo.png") : null,
            ReferenceTextureUrl = hasRef ? $"/bodies_data/{b.Id}/reference_albedo.png" : null,
            BumpTextureUrl = hasBump ? $"/bodies_data/{b.Id}/reference_bump.png" : null,
            CoverageMaskUrl = hasCoverage ? $"/bodies_data/{b.Id}/coverage_mask.png" : null,
            b.CoveragePercent,
            b.UpdatedAt,
            TotalCaptures = st?.Total ?? 0,
            CompletedCaptures = st?.Completed ?? 0,
            ProcessingCaptures = st?.Processing ?? 0,
            FailedCaptures = st?.Failed ?? 0
        };
    });

    return Results.Ok(result);
});

app.MapPost("/api/bodies/{bodyId}/import", async (
    string bodyId,
    HttpContext ctx,
    HttpRequest request,
    ObservatoryDbContext db,
    PythonEngineClient pyClient,
    AdminAuthService auth) =>
{
    bool isAdmin = auth.IsAdmin(ctx);
    if (!isAdmin && !AdminAuthService.IsPrivateLanOrLoopback(ctx))
        return UnauthorizedAdminResult();

    var bid = (bodyId ?? string.Empty).Trim().ToLowerInvariant();
    var body = await db.CelestialBodies.FindAsync(bid);
    if (body is null)
        return Results.NotFound(new { error = $"Corpo planetário não encontrado: '{bodyId}'." });

    if (!request.HasFormContentType)
        return Results.BadRequest(new { error = "Requisição deve ser multipart/form-data." });

    var form = await request.ReadFormAsync();
    var files = form.Files.Where(IsSupportedPlanetaryFile).ToList();
    if (files.Count == 0)
        return Results.BadRequest(new { error = "Nenhum arquivo de imagem suportado enviado (TIFF, PNG, JPEG, WebP, FITS)." });

    string? manualDateRaw = form["capturedAtUtc"].FirstOrDefault();
    string? manualOptics = form["telescopeOptics"].FirstOrDefault();
    double? observerLat = double.TryParse(form["observerLat"].FirstOrDefault(), System.Globalization.NumberStyles.Float, System.Globalization.CultureInfo.InvariantCulture, out var oLat) ? oLat : null;
    double? observerLon = double.TryParse(form["observerLon"].FirstOrDefault(), System.Globalization.NumberStyles.Float, System.Globalization.CultureInfo.InvariantCulture, out var oLon) ? oLon : null;

    // Optional per-file metadata overrides JSON array: [{"index":0,"capturedAtUtc":"...","telescopeOptics":"..."}]
    var perFileMeta = new Dictionary<int, (string? Date, string? Optics)>();
    var fileMetaRaw = form["fileMeta"].FirstOrDefault();
    if (!string.IsNullOrWhiteSpace(fileMetaRaw))
    {
        try
        {
            using var doc = JsonDocument.Parse(fileMetaRaw);
            if (doc.RootElement.ValueKind == JsonValueKind.Array)
            {
                int idx = 0;
                foreach (var el in doc.RootElement.EnumerateArray())
                {
                    int key = el.TryGetProperty("index", out var ip) && ip.TryGetInt32(out var iv) ? iv : idx;
                    string? d = el.TryGetProperty("capturedAtUtc", out var dp) && dp.ValueKind == JsonValueKind.String ? dp.GetString() : null;
                    string? o = el.TryGetProperty("telescopeOptics", out var op) && op.ValueKind == JsonValueKind.String ? op.GetString() : null;
                    perFileMeta[key] = (d, o);
                    idx++;
                }
            }
        }
        catch { }
    }

    if (!TryResolveChildPath(bodiesDirFull, Path.Combine(bid, "raw"), out var rawDir))
        return Results.BadRequest(new { error = "Diretório inválido para o corpo planetário." });
    Directory.CreateDirectory(rawDir);

    var created = new List<object>();
    for (int i = 0; i < files.Count; i++)
    {
        var file = files[i];
        var captureId = Guid.NewGuid().ToString();
        var cleanName = SanitizeImageFileName(file);
        var storedName = $"{captureId}_{cleanName}";
        var destPath = Path.Combine(rawDir, storedName);

        await using (var fs = File.Create(destPath))
        {
            await file.CopyToAsync(fs);
        }

        // Extract EXIF date / focal length automatically
        var detailed = ImageMetadataExtractor.ExtractDetailedFromFile(destPath);

        perFileMeta.TryGetValue(i, out var itemMeta);
        string? effectiveDateStr = !string.IsNullOrWhiteSpace(itemMeta.Date)
            ? itemMeta.Date
            : (!string.IsNullOrWhiteSpace(manualDateRaw) ? manualDateRaw : null);

        DateTime capturedUtc;
        if (!string.IsNullOrWhiteSpace(effectiveDateStr))
        {
            capturedUtc = ParsePlanetaryUtcOrFallback(effectiveDateStr, DateTime.UtcNow);
        }
        else if (!string.IsNullOrWhiteSpace(detailed.ExifCaptureTime))
        {
            capturedUtc = ParsePlanetaryUtcOrFallback(detailed.ExifCaptureTime, DateTime.UtcNow);
        }
        else
        {
            var fromName = ImageMetadataExtractor.TryParseDateFromFileName(cleanName);
            capturedUtc = ParsePlanetaryUtcOrFallback(fromName, DateTime.UtcNow);
        }

        string? optics = !string.IsNullOrWhiteSpace(itemMeta.Optics)
            ? itemMeta.Optics!.Trim()
            : (!string.IsNullOrWhiteSpace(manualOptics)
                ? manualOptics!.Trim()
                : (detailed.FocalLengthMm.HasValue ? $"{detailed.FocalLengthMm.Value:0.#}mm" : null));

        var record = new PlanetaryCapture
        {
            Id = captureId,
            BodyId = bid,
            FileName = cleanName,
            CapturedAtUtc = capturedUtc,
            TelescopeOptics = optics,
            Status = "Pending"
        };

        db.PlanetaryCaptures.Add(record);
        await db.SaveChangesAsync();

        var queued = await pyClient.EnqueuePlanetaryCaptureAsync(
            captureId: record.Id,
            bodyId: bid,
            filePath: destPath,
            capturedAtUtc: record.CapturedAtUtc.ToString("O"),
            telescopeOptics: record.TelescopeOptics,
            observerLat: observerLat,
            observerLon: observerLon);

        if (!queued)
        {
            record.ErrorMessage = $"Aguardando motor científico Python ({pyClient.BaseUrl}).";
            await db.SaveChangesAsync();
        }

        created.Add(new
        {
            record.Id,
            record.BodyId,
            record.FileName,
            record.CapturedAtUtc,
            record.TelescopeOptics,
            record.Status,
            queued
        });
    }

    return Results.Accepted(value: new
    {
        bodyId = bid,
        importedCount = created.Count,
        captures = created
    });
});

app.MapPost("/api/planetary/webhook", async (
    PlanetaryWebhookDto dto,
    ObservatoryDbContext db) =>
{
    if (string.IsNullOrWhiteSpace(dto.CaptureId))
        return Results.BadRequest(new { error = "CaptureId é obrigatório." });

    var cap = await db.PlanetaryCaptures.FindAsync(dto.CaptureId);
    if (cap is null)
        return Results.NotFound(new { error = "Captura planetária não encontrada." });

    if (!string.IsNullOrWhiteSpace(dto.Status))
        cap.Status = dto.Status.Trim();
    if (dto.ErrorMessage is not null)
        cap.ErrorMessage = string.IsNullOrWhiteSpace(dto.ErrorMessage) ? null : dto.ErrorMessage;
    if (dto.SubsolarLat.HasValue) cap.SubsolarLat = dto.SubsolarLat;
    if (dto.SubsolarLon.HasValue) cap.SubsolarLon = dto.SubsolarLon;
    if (dto.LibrationLat.HasValue) cap.LibrationLat = dto.LibrationLat;
    if (dto.LibrationLon.HasValue) cap.LibrationLon = dto.LibrationLon;
    if (!string.IsNullOrWhiteSpace(dto.LayerTextureUrl)) cap.LayerTextureUrl = dto.LayerTextureUrl;

    var bid = !string.IsNullOrWhiteSpace(dto.BodyId) ? dto.BodyId.Trim().ToLowerInvariant() : cap.BodyId;
    if (string.Equals(cap.Status, "Completed", StringComparison.OrdinalIgnoreCase))
    {
        var body = await db.CelestialBodies.FindAsync(bid);
        if (body is not null)
        {
            if (!string.IsNullOrWhiteSpace(dto.MosaicTextureUrl))
                body.MosaicTextureUrl = dto.MosaicTextureUrl;
            if (dto.CoveragePercent.HasValue && double.IsFinite(dto.CoveragePercent.Value))
                body.CoveragePercent = Math.Round(dto.CoveragePercent.Value, 3);
            body.UpdatedAt = DateTime.UtcNow;
        }
    }

    await db.SaveChangesAsync();
    return Results.Ok(new { updated = cap.Id, bodyId = bid, status = cap.Status });
}).WithMetadata(new RequireLoopbackMetadata());

app.MapGet("/api/bodies/{bodyId}/features", async (string bodyId, ObservatoryDbContext db) =>
{
    var bid = (bodyId ?? string.Empty).Trim().ToLowerInvariant();
    var features = await db.SurfaceFeatures
        .Where(f => f.BodyId == bid)
        .OrderByDescending(f => f.DiameterKm)
        .Select(f => new
        {
            f.Id,
            f.BodyId,
            f.Name,
            f.FeatureType,
            f.Latitude,
            f.Longitude,
            f.DiameterKm
        })
        .ToListAsync();

    // If DB had no features yet (e.g. JSON generated after first boot), try loading from JSON on the fly
    if (features.Count == 0 && (File.Exists(planetaryFeaturesJsonPath) || File.Exists(lunarFeaturesJsonPath)))
    {
        var src = File.Exists(planetaryFeaturesJsonPath) ? planetaryFeaturesJsonPath : lunarFeaturesJsonPath;
        try
        {
            using var doc = JsonDocument.Parse(await File.ReadAllTextAsync(src));
            if (doc.RootElement.ValueKind == JsonValueKind.Array)
            {
                var seeded = new List<SurfaceFeature>();
                foreach (var el in doc.RootElement.EnumerateArray())
                {
                    var fBody = (el.TryGetProperty("body_id", out var bp) ? bp.GetString() : "moon")?.Trim().ToLowerInvariant() ?? "moon";
                    if (fBody != bid) continue;
                    var fName = el.TryGetProperty("name", out var np) ? np.GetString() : null;
                    if (string.IsNullOrWhiteSpace(fName)) continue;
                    seeded.Add(new SurfaceFeature
                    {
                        BodyId = fBody,
                        Name = fName.Trim(),
                        FeatureType = (el.TryGetProperty("type", out var tp) ? tp.GetString() : "Crater") ?? "Crater",
                        Latitude = el.TryGetProperty("lat", out var lap) && lap.TryGetDouble(out var lav) ? lav : 0.0,
                        Longitude = el.TryGetProperty("lon", out var lop) && lop.TryGetDouble(out var lov) ? lov : 0.0,
                        DiameterKm = el.TryGetProperty("diameter_km", out var dp) && dp.TryGetDouble(out var dv) ? dv : 0.0
                    });
                }
                if (seeded.Count > 0)
                {
                    db.SurfaceFeatures.AddRange(seeded);
                    await db.SaveChangesAsync();
                    return Results.Ok(seeded.OrderByDescending(f => f.DiameterKm).Select(f => new
                    {
                        f.Id,
                        f.BodyId,
                        f.Name,
                        f.FeatureType,
                        f.Latitude,
                        f.Longitude,
                        f.DiameterKm
                    }));
                }
            }
        }
        catch { }
    }

    return Results.Ok(features);
});

app.MapGet("/api/bodies/{bodyId}/layers", async (string bodyId, ObservatoryDbContext db) =>
{
    var bid = (bodyId ?? string.Empty).Trim().ToLowerInvariant();
    var layers = await db.PlanetaryCaptures
        .Where(c => c.BodyId == bid)
        .OrderByDescending(c => c.CapturedAtUtc)
        .Select(c => new
        {
            c.Id,
            c.BodyId,
            c.FileName,
            c.CapturedAtUtc,
            c.TelescopeOptics,
            c.Status,
            c.ErrorMessage,
            c.SubsolarLat,
            c.SubsolarLon,
            c.LibrationLat,
            c.LibrationLon,
            c.LayerTextureUrl
        })
        .ToListAsync();

    return Results.Ok(layers);
});

app.Run();

sealed class RequireAdminMetadata { }
sealed class RequireLoopbackMetadata { }

sealed record WcsParsedMeta(
    int? ImageWidth,
    int? ImageHeight,
    double? PixelScaleArcsec,
    string? WcsProjection,
    int? SipOrder,
    double? CrpixX,
    double? CrpixY,
    double[][]? CdMatrix,
    double? SkyAreaSqDeg,
    double[]? ASip,
    double[]? BSip,
    double? SipNorm);

sealed record CachedTechnicalMeta(
    long ImageTicks,
    string? ImagePath,
    long WcsTicks,
    string? WcsPath,
    DetailedImageMetadataResult ImageMeta,
    WcsParsedMeta WcsMeta);
