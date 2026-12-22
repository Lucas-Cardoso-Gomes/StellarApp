using AstroObservatory.Data;
using AstroObservatory.Models;
using AstroObservatory.Services;
using Microsoft.EntityFrameworkCore;

namespace AstroObservatory.Endpoints;

public static class MosaicEndpoints
{
    public static void MapMosaicEndpoints(this IEndpointRouteBuilder app)
    {
        var hwGroup = app.MapGroup("/api/hardware").RequireAdmin();

        hwGroup.MapGet("/status", async (PythonEngineClient py, CancellationToken ct) =>
        {
            var hw = await py.GetHardwareStatusAsync(ct);
            return hw is null ? Results.StatusCode(StatusCodes.Status503ServiceUnavailable) : Results.Ok(hw);
        });

        hwGroup.MapPut("/mode", async (SetHardwareModeRequestDto req, PythonEngineClient py, CancellationToken ct) =>
        {
            var mode = (req.Mode ?? string.Empty).Trim().ToLowerInvariant();
            if (mode is not ("auto" or "gpu" or "cpu"))
                return Results.BadRequest(new { error = "Modo inválido. Use 'auto', 'gpu' ou 'cpu'." });

            var hw = await py.SetHardwareModeAsync(mode, ct);
            return hw is null ? Results.StatusCode(StatusCodes.Status503ServiceUnavailable) : Results.Ok(hw);
        });

        var mosaicGroup = app.MapGroup("/api/mosaic");

        mosaicGroup.MapPost("/reprocess", async (PythonEngineClient pyClient, CancellationToken ct) =>
        {
            var (ok, jobId, queueSize, recoveredPending, reprocessStatus) =
                await pyClient.TriggerMosaicReprocessDetailedAsync(ct);
            if (!ok)
            {
                return Results.Json(
                    new { queued = false, error = "Motor científico Python offline ou indisponível." },
                    statusCode: StatusCodes.Status503ServiceUnavailable);
            }
            return Results.Accepted(value: new
            {
                queued = true,
                jobId,
                queueSize,
                recoveredPending,
                reprocessStatus
            });
        }).RequireAdmin();

        // Contract §4: POST /api/mosaic/export-hips (admin)
        mosaicGroup.MapPost("/export-hips", async (PythonEngineClient pyClient, CancellationToken ct) =>
        {
            var upstream = await pyClient.TriggerHipsExportAsync(ct);
            if (upstream is null)
            {
                return Results.Json(
                    new { queued = false, error = "Motor científico Python offline ou indisponível." },
                    statusCode: StatusCodes.Status503ServiceUnavailable);
            }
            return Results.Content(upstream.Body, upstream.ContentType, statusCode: upstream.StatusCode);
        }).RequireAdmin();

        // Contract §4: GET /api/mosaic/export-hips/status (public)
        mosaicGroup.MapGet("/export-hips/status", async (PythonEngineClient pyClient, CancellationToken ct) =>
        {
            var upstream = await pyClient.GetHipsExportStatusAsync(ct);
            if (upstream is null)
            {
                return Results.Json(
                    new { error = "Motor científico Python offline ou indisponível." },
                    statusCode: StatusCodes.Status503ServiceUnavailable);
            }
            return Results.Content(upstream.Body, upstream.ContentType, statusCode: upstream.StatusCode);
        });

        // Contract §4: GET /api/transients?a=<idA>&b=<idB> (public)
        app.MapGet("/api/transients", async (
            string? a,
            string? b,
            HttpContext ctx,
            ObservatoryDbContext db,
            AdminAuthService auth,
            PythonEngineClient pyClient,
            CancellationToken ct) =>
        {
            if (!PathSafety.IsSafeCaptureId(a) || !PathSafety.IsSafeCaptureId(b) || string.Equals(a, b, StringComparison.Ordinal))
            {
                return Results.BadRequest(new { error = "Parâmetros 'a' e 'b' devem ser identificadores de captura válidos e distintos." });
            }

            var caps = await db.Captures
                .AsNoTracking()
                .Where(c => c.CaptureId == a || c.CaptureId == b)
                .Select(c => new { c.CaptureId, c.Status, c.IsVisible })
                .ToListAsync(ct);

            if (caps.Count != 2)
                return Results.NotFound(new { error = "Uma ou ambas as capturas não foram encontradas." });

            if (!auth.IsAdmin(ctx) && caps.Any(c => c.Status != "COMPLETED" || !c.IsVisible))
                return Results.NotFound(new { error = "Uma ou ambas as capturas não estão disponíveis." });

            var upstream = await pyClient.GetTransientsAsync(a!, b!, ct);
            if (upstream is null)
            {
                return Results.Json(
                    new { error = "Motor científico Python offline ou indisponível." },
                    statusCode: StatusCodes.Status503ServiceUnavailable);
            }
            return Results.Content(upstream.Body, upstream.ContentType, statusCode: upstream.StatusCode);
        });

        // DeepZoom manifest & tiles (contract §5)
        var tilesGroup = app.MapGroup("/mosaic_tiles");

        tilesGroup.MapGet("/sky_mosaic.dzi", async (HttpResponse response, AppPaths paths) =>
        {
            response.Headers.CacheControl = "no-cache, no-store, must-revalidate";
            var dziPath = Path.Combine(paths.MosaicTilesDir, "sky_mosaic.dzi");
            var dziBytes = await SharedFileIO.TryReadAllBytesSharedAsync(dziPath);
            if (dziBytes is not null && dziBytes.Length > 0)
            {
                return Results.Bytes(dziBytes, "application/xml");
            }
            const string fallbackXml =
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                "<Image xmlns=\"http://schemas.microsoft.com/deepzoom/2008\" Format=\"jpg\" Overlap=\"0\" TileSize=\"256\">\n" +
                "  <Size Width=\"16384\" Height=\"8192\"/>\n" +
                "</Image>\n";
            return Results.Content(fallbackXml, "application/xml");
        });

        tilesGroup.MapGet("/sky_mosaic_files/{level:int}/{fileName}", (
            int level,
            string fileName,
            HttpContext ctx,
            AppPaths paths,
            BlankTileProvider blankProvider) =>
        {
            if (level < 0 || level > 32 ||
                string.IsNullOrWhiteSpace(fileName) ||
                fileName.Contains("..", StringComparison.Ordinal) ||
                fileName.Contains('/') ||
                fileName.Contains('\\'))
            {
                return Results.BadRequest();
            }

            bool hasVersionQuery = ctx.Request.Query.TryGetValue("v", out var vVal) &&
                                   !string.IsNullOrWhiteSpace(vVal.ToString());
            ctx.Response.Headers.CacheControl = hasVersionQuery
                ? "public, max-age=31536000, immutable"
                : "no-cache";

            var filesRootFull = Path.GetFullPath(Path.Combine(paths.MosaicTilesDir, "sky_mosaic_files"))
                .TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar) + Path.DirectorySeparatorChar;
            var relTilePath = Path.Combine(level.ToString(), fileName);
            if (!PathSafety.TryResolveChildPath(filesRootFull, relTilePath, out var tilePath))
            {
                return Results.BadRequest();
            }

            var fi = new FileInfo(tilePath);
            if (fi.Exists && fi.Length > 0)
            {
                var contentType = Path.GetExtension(fileName).ToLowerInvariant() switch
                {
                    ".webp" => "image/webp",
                    ".png" => "image/png",
                    _ => "image/jpeg"
                };
                return Results.File(tilePath, contentType);
            }

            return Results.Bytes(blankProvider.GetBlankTileBytes(), "image/jpeg");
        });
    }
}
