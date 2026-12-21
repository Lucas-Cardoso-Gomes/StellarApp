using AstroObservatory.Data;
using AstroObservatory.Models;
using AstroObservatory.Services;
using Microsoft.AspNetCore.StaticFiles;
using Microsoft.EntityFrameworkCore;

namespace AstroObservatory.Endpoints;

public static class CapturesEndpoints
{
    private const long UploadMaxBodyBytes = 512L * 1024 * 1024;

    public static void MapCapturesEndpoints(this IEndpointRouteBuilder app)
    {
        var group = app.MapGroup("/api/captures");

        group.MapPost("/upload", async (
            HttpContext ctx,
            HttpRequest request,
            ObservatoryDbContext db,
            PythonEngineClient pyClient,
            AdminAuthService auth,
            UploadRateLimiter uploadLimiter,
            CaptureStorage storage,
            CancellationToken ct) =>
        {
            bool isAdmin = auth.IsAdmin(ctx);
            if (!isAdmin)
            {
                if (!AdminAuthService.IsPrivateLanOrLoopback(ctx))
                {
                    return Results.Json(
                        new { error = "Acesso restrito ao administrador." },
                        statusCode: StatusCodes.Status401Unauthorized);
                }

                if (!uploadLimiter.TryAcquire(ctx))
                {
                    return Results.Json(
                        new { error = "Limite de envios por IP atingido. Aguarde alguns minutos." },
                        statusCode: StatusCodes.Status429TooManyRequests);
                }
            }

            if (!request.HasFormContentType)
            {
                return isAdmin
                    ? Results.BadRequest(new { error = "Expected multipart/form-data" })
                    : Results.Json(
                        new { error = "Acesso restrito ao administrador." },
                        statusCode: StatusCodes.Status401Unauthorized);
            }

            IFormCollection form;
            try
            {
                form = await request.ReadFormAsync(ct);
            }
            catch (InvalidDataException ex)
            {
                return Results.BadRequest(new { error = $"Formulário multipart inválido: {ex.Message}" });
            }

            if (!isAdmin)
            {
                var hasStackedTiff = form.Files.GetFile("stacked_linear.tiff") is not null;
                var hasTelemetryJson = form.Files.GetFile(CaptureStorage.TelemetryFileName) is not null;
                if (!hasStackedTiff || !hasTelemetryJson)
                {
                    return Results.Json(
                        new { error = "Acesso restrito ao administrador." },
                        statusCode: StatusCodes.Status401Unauthorized);
                }
            }

            var validationError = CaptureStorage.ValidateUploadedFiles(form.Files);
            if (validationError is not null)
            {
                return Results.BadRequest(new { error = validationError });
            }

            var imageFormFile = form.Files.GetFile("stacked_linear.tiff")
                ?? form.Files.GetFile("image")
                ?? form.Files.FirstOrDefault(CaptureStorage.IsSupportedImageFile);

            if (imageFormFile is null || imageFormFile.Length == 0)
                return Results.BadRequest(new { error = "Missing science image file (stacked_linear.tiff or image)." });

            string? telemetryRaw = null;
            try
            {
                var telemetryFile = form.Files.GetFile(CaptureStorage.TelemetryFileName);
                if (telemetryFile is not null && telemetryFile.Length > 0)
                {
                    telemetryRaw = await CaptureStorage.ReadTelemetryAsync(telemetryFile, ct);
                }
                else if (form.TryGetValue("telemetry", out var telField) && !string.IsNullOrWhiteSpace(telField))
                {
                    var rawField = telField.ToString();
                    if (rawField.Length > CaptureStorage.MaxTelemetryBytes)
                        return Results.BadRequest(new { error = "Campo telemetry excede o limite de 1 MB." });
                    telemetryRaw = rawField;
                }
            }
            catch (InvalidDataException ex)
            {
                return Results.BadRequest(new { error = ex.Message });
            }

            var previewFormFile = form.Files.GetFile(CaptureStorage.PreviewFileName);

            try
            {
                var (record, queued) = await storage.SaveSingleCaptureAsync(
                    imageFormFile, previewFormFile, telemetryRaw, db, pyClient, ct);
                return Results.Accepted($"/api/captures/{record.CaptureId}", new
                {
                    captureId = record.CaptureId,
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
        }).WithMaxBodySize(UploadMaxBodyBytes);

        group.MapPost("/upload-batch", async (
            HttpRequest request,
            ObservatoryDbContext db,
            PythonEngineClient pyClient,
            CaptureStorage storage,
            CancellationToken ct) =>
        {
            if (!request.HasFormContentType)
                return Results.BadRequest(new { error = "Expected multipart/form-data" });

            IFormCollection form;
            try
            {
                form = await request.ReadFormAsync(ct);
            }
            catch (InvalidDataException ex)
            {
                return Results.BadRequest(new { error = $"Formulário multipart inválido: {ex.Message}" });
            }

            var validationError = CaptureStorage.ValidateUploadedFiles(form.Files);
            if (validationError is not null)
                return Results.BadRequest(new { error = validationError });

            var imageFiles = form.Files.Where(CaptureStorage.IsSupportedImageFile).ToList();
            if (imageFiles.Count == 0)
                return Results.BadRequest(new { error = "Nenhuma imagem válida encontrada no lote." });

            var jsonMap = new Dictionary<string, IFormFile>(StringComparer.OrdinalIgnoreCase);
            foreach (var f in form.Files)
            {
                if (CaptureStorage.HasJsonExtension(f.FileName) && f.Length > 0)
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
                else if (imageFiles.Count == 1 && jsonMap.TryGetValue(CaptureStorage.TelemetryFileName, out var t3)) matchedTel = t3;

                try
                {
                    var telemetryRaw = await CaptureStorage.ReadTelemetryAsync(matchedTel, ct);
                    var (record, queued) = await storage.SaveSingleCaptureAsync(img, null, telemetryRaw, db, pyClient, ct);
                    accepted++;
                    results.Add(new
                    {
                        file_name = fileName,
                        captureId = record.CaptureId,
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
        }).RequireAdmin().WithMaxBodySize(UploadMaxBodyBytes);

        group.MapPost("/retry-failed", async (
            ObservatoryDbContext db,
            PythonEngineClient pyClient,
            VersionTracker versions,
            CancellationToken ct) =>
        {
            var failedCaps = await db.Captures.Where(c => c.Status == "FAILED").ToListAsync(ct);
            if (failedCaps.Count == 0)
            {
                return Results.Ok(new { queued = 0, total_failed = 0 });
            }

            foreach (var cap in failedCaps)
            {
                cap.Status = "PENDING";
                cap.ErrorMessage = null;
            }
            await db.SaveChangesAsync(ct);
            versions.BumpCaptures();

            int queuedCount = 0;
            foreach (var cap in failedCaps)
            {
                if (await pyClient.EnqueueCaptureAsync(cap.CaptureId, ct))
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
                await db.SaveChangesAsync(ct);
            }

            return Results.Accepted(value: new { queued = queuedCount, total_failed = failedCaps.Count });
        }).RequireAdmin();

        group.MapPost("/process-pending", async (PythonEngineClient pyClient, CancellationToken ct) =>
        {
            var ok = await pyClient.ProcessPendingCapturesAsync(ct);
            return ok ? Results.Accepted() : Results.StatusCode(StatusCodes.Status503ServiceUnavailable);
        }).RequireAdmin();

        group.MapGet("/", async (
            HttpContext ctx,
            ObservatoryDbContext db,
            AdminAuthService auth,
            WcsMetaService wcsMeta,
            CancellationToken ct) =>
        {
            bool isAdmin = auth.IsAdmin(ctx);
            var records = isAdmin
                ? await db.Captures
                    .AsNoTracking()
                    .OrderByDescending(c => c.LayerOrder)
                    .ThenByDescending(c => c.CreatedUtc)
                    .ToListAsync(ct)
                : await db.Captures
                    .AsNoTracking()
                    .Where(c => c.Status == "COMPLETED" && c.IsVisible)
                    .OrderByDescending(c => c.CreatedUtc)
                    .ToListAsync(ct);

            var result = new List<CaptureListItemDto>(records.Count);
            foreach (var cap in records)
            {
                var meta = await wcsMeta.GetTechnicalMetaAsync(cap);
                result.Add(CaptureDtoMapper.BuildListItem(cap, meta, isAdmin));
            }
            return Results.Ok(result);
        });

        group.MapGet("/duplicates", async (
            string? mode,
            ObservatoryDbContext db,
            PythonEngineClient pyClient,
            DuplicateCaptureService dupService,
            WcsMetaService wcsMeta,
            AppPaths paths,
            CancellationToken ct) =>
        {
            var normalizedMode = string.Equals(mode?.Trim(), "pixel", StringComparison.OrdinalIgnoreCase)
                ? "pixel"
                : "exact";

            var records = await db.Captures
                .AsNoTracking()
                .OrderByDescending(c => c.LayerOrder)
                .ThenByDescending(c => c.CreatedUtc)
                .ToListAsync(ct);

            var dtos = new List<CaptureListItemDto>(records.Count);
            foreach (var cap in records)
            {
                var meta = await wcsMeta.GetTechnicalMetaAsync(cap);
                dtos.Add(CaptureDtoMapper.BuildListItem(cap, meta, isAdmin: true));
            }

            var pixelHashes = normalizedMode == "pixel" && records.Count > 1
                ? await pyClient.GetPixelHashesAsync(ct)
                : null;

            var scanResult = dupService.ScanDuplicates(dtos, paths.CapturesDir, pixelHashes, normalizedMode);
            return Results.Ok(scanResult);
        }).RequireAdmin();

        group.MapPost("/delete-batch", async (
            BatchDeleteCapturesRequestDto req,
            ObservatoryDbContext db,
            PythonEngineClient pyClient,
            CaptureStorage storage,
            VersionTracker versions,
            CancellationToken ct) =>
        {
            if (req.CaptureIds is null || req.CaptureIds.Count == 0)
                return Results.BadRequest(new { error = "Nenhuma captura informada para exclusão." });

            var validIds = req.CaptureIds
                .Where(PathSafety.IsSafeCaptureId)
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
                    .ToListAsync(ct);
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
                    .ToListAsync(ct);
                if (relatedResolved.Count > 0)
                {
                    db.ResolvedOverlaps.RemoveRange(relatedResolved);
                }
            }

            await db.SaveChangesAsync(ct);
            versions.BumpCaptures();

            await storage.DeleteCaptureArtifactsAsync(deletedIds);

            bool reprocessing = false;
            int reprocessJobId = 0;
            ReprocessStatusDto? reprocessStatus = null;
            if (req.Reprocess && hadVisibleCompleted)
            {
                var (ok, jobId, _, _, status) = await pyClient.TriggerMosaicReprocessDetailedAsync(ct);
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
        }).RequireAdmin();

        group.MapGet("/{id}", async (
            string id,
            HttpContext ctx,
            ObservatoryDbContext db,
            AdminAuthService auth,
            WcsMetaService wcsMeta,
            CancellationToken ct) =>
        {
            if (!PathSafety.IsSafeCaptureId(id))
                return Results.BadRequest(new { error = "Identificador de captura inválido." });

            var cap = await db.Captures.AsNoTracking().FirstOrDefaultAsync(c => c.CaptureId == id, ct);
            if (cap is null) return Results.NotFound();

            bool isAdmin = auth.IsAdmin(ctx);
            if (!isAdmin && (cap.Status != "COMPLETED" || !cap.IsVisible))
                return Results.NotFound();

            var cached = await wcsMeta.GetTechnicalMetaAsync(cap);
            return isAdmin
                ? Results.Ok(CaptureDtoMapper.BuildAdminDetail(cap, cached))
                : Results.Ok(CaptureDtoMapper.BuildPublicDetail(cap, cached));
        });

        group.MapDelete("/{id}", async (
            string id,
            ObservatoryDbContext db,
            CaptureStorage storage,
            VersionTracker versions,
            CancellationToken ct) =>
        {
            if (!PathSafety.IsSafeCaptureId(id))
                return Results.BadRequest(new { error = "Identificador de captura inválido." });

            var cap = await db.Captures.FindAsync(new object[] { id }, ct);
            if (cap is null) return Results.NotFound();

            db.Captures.Remove(cap);
            var relatedResolved = await db.ResolvedOverlaps
                .Where(r => r.CaptureIdA == id || r.CaptureIdB == id)
                .ToListAsync(ct);
            if (relatedResolved.Count > 0)
            {
                db.ResolvedOverlaps.RemoveRange(relatedResolved);
            }
            await db.SaveChangesAsync(ct);
            versions.BumpCaptures();

            await storage.DeleteCaptureArtifactsAsync(new[] { id });

            return Results.Ok(new { deleted = id });
        }).RequireAdmin();

        group.MapGet("/{id}/download", async (
            string id,
            ObservatoryDbContext db,
            AppPaths paths,
            FileExtensionContentTypeProvider contentTypeProvider,
            CancellationToken ct) =>
        {
            if (!PathSafety.IsSafeCaptureId(id))
                return Results.BadRequest(new { error = "Identificador de captura inválido." });

            var cap = await db.Captures.AsNoTracking().FirstOrDefaultAsync(c => c.CaptureId == id, ct);
            if (cap is null)
                return Results.NotFound();

            if (!PathSafety.TryResolveChildPath(paths.CapturesDirFull, id, out var capDir))
                return Results.BadRequest();

            var imgPath = CaptureStorage.FindCaptureImagePath(capDir, cap.ImageFileName);
            if (string.IsNullOrWhiteSpace(imgPath) || !File.Exists(imgPath))
                return Results.NotFound();

            var fileName = Path.GetFileName(imgPath);
            if (!contentTypeProvider.TryGetContentType(fileName, out var mimeType))
                mimeType = "application/octet-stream";

            return Results.File(imgPath, mimeType, fileDownloadName: fileName, enableRangeProcessing: true);
        }).RequireAdmin();

        // Contract §4: GET /api/captures/{id}/annotations?magLimit=6.5 (public)
        group.MapGet("/{id}/annotations", async (
            string id,
            double? magLimit,
            HttpContext ctx,
            ObservatoryDbContext db,
            AdminAuthService auth,
            PythonEngineClient pyClient,
            CancellationToken ct) =>
        {
            if (!PathSafety.IsSafeCaptureId(id))
                return Results.BadRequest(new { error = "Identificador de captura inválido." });

            var cap = await db.Captures.AsNoTracking().FirstOrDefaultAsync(c => c.CaptureId == id, ct);
            if (cap is null)
                return Results.NotFound();

            if (!auth.IsAdmin(ctx) && (cap.Status != "COMPLETED" || !cap.IsVisible))
                return Results.NotFound();

            double effectiveMag = magLimit.HasValue && double.IsFinite(magLimit.Value)
                ? Math.Clamp(magLimit.Value, 1.0, 12.0)
                : 6.5;

            var upstream = await pyClient.GetAnnotationsAsync(id, effectiveMag, ct);
            if (upstream is null)
            {
                return Results.Json(
                    new { error = "Motor científico Python offline ou indisponível." },
                    statusCode: StatusCodes.Status503ServiceUnavailable);
            }

            return Results.Content(upstream.Body, upstream.ContentType, statusCode: upstream.StatusCode);
        });

        // Contract §4: GET /api/captures/{id}/export/fits (public)
        group.MapGet("/{id}/export/fits", async (
            string id,
            HttpContext ctx,
            ObservatoryDbContext db,
            AdminAuthService auth,
            PythonEngineClient pyClient,
            AppPaths paths,
            CancellationToken ct) =>
        {
            if (!PathSafety.IsSafeCaptureId(id))
                return Results.BadRequest(new { error = "Identificador de captura inválido." });

            var cap = await db.Captures.AsNoTracking().FirstOrDefaultAsync(c => c.CaptureId == id, ct);
            if (cap is null)
                return Results.NotFound();

            if (!auth.IsAdmin(ctx) && (cap.Status != "COMPLETED" || !cap.IsVisible))
                return Results.NotFound();

            var (statusCode, fitsPath, errorBody) = await pyClient.RequestFitsExportAsync(id, ct);
            if (statusCode == StatusCodes.Status503ServiceUnavailable)
            {
                return Results.Json(
                    new { error = "Motor científico Python offline ou indisponível." },
                    statusCode: StatusCodes.Status503ServiceUnavailable);
            }

            if (statusCode < 200 || statusCode >= 300)
            {
                if (!string.IsNullOrWhiteSpace(errorBody))
                    return Results.Content(errorBody, "application/json; charset=utf-8", statusCode: statusCode);
                return Results.StatusCode(statusCode);
            }

            if (!PathSafety.IsPathInside(paths.ExportsDirFull, fitsPath, out var safeFitsPath))
            {
                return Results.Json(
                    new { error = "Caminho FITS inválido retornado pelo motor científico." },
                    statusCode: StatusCodes.Status502BadGateway);
            }

            var ext = Path.GetExtension(safeFitsPath);
            if (!ext.Equals(".fits", StringComparison.OrdinalIgnoreCase) &&
                !ext.Equals(".fit", StringComparison.OrdinalIgnoreCase))
            {
                return Results.Json(
                    new { error = "Formato de arquivo FITS inválido." },
                    statusCode: StatusCodes.Status502BadGateway);
            }

            if (!File.Exists(safeFitsPath))
                return Results.NotFound(new { error = "Arquivo FITS não encontrado." });

            return Results.File(
                safeFitsPath,
                "application/fits",
                fileDownloadName: $"{id}.fits",
                enableRangeProcessing: true);
        });
    }
}
