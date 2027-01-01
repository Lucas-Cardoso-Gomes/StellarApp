using System.Data;
using System.Security.Cryptography.X509Certificates;
using System.Text.Json;
using AstroObservatory.Data;
using AstroObservatory.Endpoints;
using AstroObservatory.Services;
using Microsoft.AspNetCore.Http.Features;
using Microsoft.AspNetCore.StaticFiles;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.FileProviders;

var builder = WebApplication.CreateBuilder(args);

var paths = new AppPaths(builder.Environment.ContentRootPath);
paths.EnsureDirectories();

int webPort = int.TryParse(Environment.GetEnvironmentVariable("ASTRO_WEB_PORT"), out var parsedWebPort) &&
              parsedWebPort is > 0 and <= 65535
    ? parsedWebPort
    : 5000;

bool httpsEnabled = !string.Equals(
    Environment.GetEnvironmentVariable("ASTRO_DISABLE_HTTPS"),
    "1",
    StringComparison.OrdinalIgnoreCase);

string webScheme = httpsEnabled ? "https" : "http";
var hostInfo = new WebHostInfo(webPort, webScheme, httpsEnabled);

X509Certificate2? httpsCertificate = null;
if (httpsEnabled)
{
    var (cert, _, _) = SelfSignedCertificateService.EnsureServerCertificate(paths.DataDir);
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

const long DefaultMaxRequestBodyBytes = 2L * 1024 * 1024;
const long UploadMultipartLimitBytes = 512L * 1024 * 1024;

builder.WebHost.ConfigureKestrel(options =>
{
    // Strict 2 MB default on normal endpoints; upload endpoints raise this via MaxBodySizeMetadata
    options.Limits.MaxRequestBodySize = DefaultMaxRequestBodyBytes;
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
    options.MultipartBodyLengthLimit = UploadMultipartLimitBytes;
});

builder.Services.AddDbContext<ObservatoryDbContext>(options =>
    options.UseSqlite($"Data Source={paths.DbPath}"));

var pythonBaseUrl = Environment.GetEnvironmentVariable("ASTRO_PYTHON_URL") ?? "http://127.0.0.1:8011";
var pythonBaseUri = new Uri(pythonBaseUrl);

// Short-timeout client (3s) for Python health/status calls
builder.Services.AddHttpClient(PythonEngineClient.FastClientName, client =>
{
    client.BaseAddress = pythonBaseUri;
    client.Timeout = TimeSpan.FromSeconds(3);
});

// Long-timeout client for overlaps, pixel hashes, transients, FITS and annotations
builder.Services.AddHttpClient(PythonEngineClient.LongClientName, client =>
{
    client.BaseAddress = pythonBaseUri;
    client.Timeout = TimeSpan.FromSeconds(300);
});

var contentTypeProvider = new FileExtensionContentTypeProvider();
contentTypeProvider.Mappings[".tiff"] = "image/tiff";
contentTypeProvider.Mappings[".tif"] = "image/tiff";
contentTypeProvider.Mappings[".webp"] = "image/webp";
contentTypeProvider.Mappings[".dzi"] = "application/xml";
contentTypeProvider.Mappings[".fits"] = "application/fits";
contentTypeProvider.Mappings[".fit"] = "application/fits";
contentTypeProvider.Mappings[".apk"] = ApkDistributionService.ApkContentType;

builder.Services.AddSingleton(paths);
builder.Services.AddSingleton(hostInfo);
builder.Services.AddSingleton(contentTypeProvider);
builder.Services.AddSingleton<InternalTokenService>();
builder.Services.AddSingleton<AdminAuthService>();
builder.Services.AddSingleton<UploadRateLimiter>();
builder.Services.AddSingleton<NetworkInfoService>();
builder.Services.AddSingleton<VersionTracker>();
builder.Services.AddSingleton<WcsMetaService>();
builder.Services.AddSingleton<DuplicateCaptureService>();
builder.Services.AddSingleton<CaptureStorage>();
builder.Services.AddSingleton<CatalogService>();
builder.Services.AddSingleton<CoverageGridService>();
builder.Services.AddSingleton<ApkDistributionService>();
builder.Services.AddSingleton(new BlankTileProvider(paths.MosaicTilesDir));
builder.Services.AddSingleton<PythonEngineClient>();
builder.Services.AddHostedService<PendingCaptureRecoveryService>();

var app = builder.Build();

const string ContentSecurityPolicy =
    "default-src 'self'; " +
    "script-src 'self'; " +
    "style-src 'self' 'unsafe-inline'; " +
    "img-src 'self' data: blob:; " +
    "font-src 'self' data:; " +
    "connect-src 'self'; " +
    "worker-src 'self' blob:; " +
    "frame-ancestors 'self'; " +
    "base-uri 'self'; " +
    "form-action 'self'; " +
    "object-src 'none'";

// Security headers (same-origin policy: CORS AllowAnyOrigin intentionally omitted)
app.Use(async (ctx, next) =>
{
    ctx.Response.Headers["X-Content-Type-Options"] = "nosniff";
    ctx.Response.Headers["X-Frame-Options"] = "SAMEORIGIN";
    ctx.Response.Headers["Referrer-Policy"] = "same-origin";
    ctx.Response.Headers["Content-Security-Policy"] = ContentSecurityPolicy;
    await next();
});

// Initialize SQLite (WAL mode + idempotent migrations), auth, and internal token on startup
InitializeDatabaseAndServices(app, paths);

// Serve static web UI (offline OpenSeadragon + Observatory interface)
app.UseDefaultFiles();
app.UseStaticFiles();

// Protect sensitive static artifacts:
// - /solved/* is admin-only
// - /captures/* serves ONLY preview_stretched.jpg to public; original science images & telemetry.json are admin-only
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
    else if (path.StartsWithSegments("/captures", StringComparison.OrdinalIgnoreCase, out var remaining))
    {
        var auth = ctx.RequestServices.GetRequiredService<AdminAuthService>();
        if (!auth.IsAdmin(ctx))
        {
            var rel = (remaining.Value ?? string.Empty).TrimStart('/');
            var parts = rel.Split('/', StringSplitOptions.RemoveEmptyEntries);
            bool isPublicPreview =
                parts.Length == 2 &&
                PathSafety.IsSafeCaptureId(parts[0]) &&
                string.Equals(parts[1], CaptureStorage.PreviewFileName, StringComparison.OrdinalIgnoreCase);

            if (!isPublicPreview)
            {
                ctx.Response.StatusCode = StatusCodes.Status401Unauthorized;
                return;
            }
        }
    }

    await next();
});

app.UseStaticFiles(new StaticFileOptions
{
    FileProvider = new PhysicalFileProvider(paths.CapturesDir),
    RequestPath = "/captures",
    ContentTypeProvider = contentTypeProvider
});

app.UseStaticFiles(new StaticFileOptions
{
    FileProvider = new PhysicalFileProvider(paths.SolvedDir),
    RequestPath = "/solved",
    ContentTypeProvider = contentTypeProvider
});

// Contract §4: static HiPS tree from data/hips/ (ServeUnknownFileTypes allows extensionless 'properties')
app.UseStaticFiles(new StaticFileOptions
{
    FileProvider = new PhysicalFileProvider(paths.HipsDir),
    RequestPath = "/hips",
    ContentTypeProvider = contentTypeProvider,
    ServeUnknownFileTypes = true,
    DefaultContentType = "text/plain; charset=utf-8"
});

app.UseRouting();

// Apply per-endpoint MaxRequestBodySize override before body reading
app.Use(async (ctx, next) =>
{
    var maxBodyMeta = ctx.GetEndpoint()?.Metadata.GetMetadata<MaxBodySizeMetadata>();
    if (maxBodyMeta is not null)
    {
        var bodyLimitFeature = ctx.Features.Get<IHttpMaxRequestBodySizeFeature>();
        if (bodyLimitFeature is not null && !bodyLimitFeature.IsReadOnly)
        {
            bodyLimitFeature.MaxRequestBodySize = maxBodyMeta.Bytes;
        }
    }

    await next();
});

app.MapAuthEndpoints();
app.MapCapturesEndpoints();
app.MapOverlapsEndpoints();
app.MapLayersEndpoints();
app.MapMosaicEndpoints();
app.MapStatsEndpoints();
app.MapCatalogEndpoints();
app.MapInternalEndpoints();
app.MapExportEndpoints();
app.MapAppEndpoints();

app.Run();

static void InitializeDatabaseAndServices(WebApplication app, AppPaths paths)
{
    using var scope = app.Services.CreateScope();
    var db = scope.ServiceProvider.GetRequiredService<ObservatoryDbContext>();
    db.Database.EnsureCreated();
    db.Database.ExecuteSqlRaw("PRAGMA journal_mode=WAL;");

    var conn = db.Database.GetDbConnection();
    if (conn.State != ConnectionState.Open) conn.Open();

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

    // Legacy layer & exposure columns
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

    // Contract §3 nullable quality / photometry columns (idempotent)
    if (!existingCols.Contains("LimitingMag"))
        db.Database.ExecuteSqlRaw("ALTER TABLE Captures ADD COLUMN LimitingMag REAL NULL;");
    if (!existingCols.Contains("SkyBrightnessMagArcsec2"))
        db.Database.ExecuteSqlRaw("ALTER TABLE Captures ADD COLUMN SkyBrightnessMagArcsec2 REAL NULL;");
    if (!existingCols.Contains("PhotometricZeroPoint"))
        db.Database.ExecuteSqlRaw("ALTER TABLE Captures ADD COLUMN PhotometricZeroPoint REAL NULL;");
    if (!existingCols.Contains("FwhmArcsec"))
        db.Database.ExecuteSqlRaw("ALTER TABLE Captures ADD COLUMN FwhmArcsec REAL NULL;");
    if (!existingCols.Contains("Elongation"))
        db.Database.ExecuteSqlRaw("ALTER TABLE Captures ADD COLUMN Elongation REAL NULL;");
    if (!existingCols.Contains("QualityScore"))
        db.Database.ExecuteSqlRaw("ALTER TABLE Captures ADD COLUMN QualityScore REAL NULL;");
    if (!existingCols.Contains("DetectedStars"))
        db.Database.ExecuteSqlRaw("ALTER TABLE Captures ADD COLUMN DetectedStars INTEGER NULL;");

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

    // Backfill real exposure metadata for legacy captures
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
            catch
            {
                // Fallback to image metadata below
            }
        }

        if (!resolvedFromTelemetry)
        {
            var capDir = Path.Combine(paths.CapturesDir, cap.CaptureId);
            var imgPath = CaptureStorage.FindCaptureImagePath(capDir, cap.ImageFileName);
            CaptureStorage.ApplyImageMetadataToRecord(cap, imgPath, overwriteMissingExposure: true);
        }
        dbDirty = true;
    }

    if (dbDirty)
    {
        db.SaveChanges();
    }

    // Ensure ResolvedOverlaps, AdminSettings, and AdminSessions tables exist for existing SQLite databases
    db.Database.ExecuteSqlRaw("""
        CREATE TABLE IF NOT EXISTS "ResolvedOverlaps" (
            "PairKey" TEXT NOT NULL CONSTRAINT "PK_ResolvedOverlaps" PRIMARY KEY,
            "CaptureIdA" TEXT NOT NULL,
            "CaptureIdB" TEXT NOT NULL,
            "ResolvedUtc" TEXT NOT NULL
        );
        CREATE INDEX IF NOT EXISTS "IX_ResolvedOverlaps_CaptureIdA" ON "ResolvedOverlaps" ("CaptureIdA");
        CREATE INDEX IF NOT EXISTS "IX_ResolvedOverlaps_CaptureIdB" ON "ResolvedOverlaps" ("CaptureIdB");

        CREATE TABLE IF NOT EXISTS "AdminSettings" (
            "Key" TEXT NOT NULL CONSTRAINT "PK_AdminSettings" PRIMARY KEY,
            "Value" TEXT NOT NULL,
            "UpdatedUtc" TEXT NOT NULL
        );

        CREATE TABLE IF NOT EXISTS "AdminSessions" (
            "SessionId" TEXT NOT NULL CONSTRAINT "PK_AdminSessions" PRIMARY KEY,
            "CreatedUtc" TEXT NOT NULL,
            "ExpiresUtc" TEXT NOT NULL
        );
        """);

    // Legacy cleanup: the planetary/lunar 3D module was removed. Drop its tables if they still exist.
    db.Database.ExecuteSqlRaw("""
        DROP TABLE IF EXISTS "PlanetaryCaptures";
        DROP TABLE IF EXISTS "SurfaceFeatures";
        DROP TABLE IF EXISTS "CelestialBodies";
        """);

    // Seed VersionTracker from DB timestamps so version is monotonic
    var versions = scope.ServiceProvider.GetRequiredService<VersionTracker>();
    if (orderedCaps.Count > 0)
    {
        var maxCreated = orderedCaps[^1].CreatedUtc;
        var maxMs = new DateTimeOffset(DateTime.SpecifyKind(maxCreated, DateTimeKind.Utc)).ToUnixTimeMilliseconds();
        versions.SeedCaptures(maxMs);
    }

    // Eagerly materialize data/.internal_token on boot (contract §1)
    _ = scope.ServiceProvider.GetRequiredService<InternalTokenService>();

    var adminAuth = scope.ServiceProvider.GetRequiredService<AdminAuthService>();
    adminAuth.Initialize(db);
}
