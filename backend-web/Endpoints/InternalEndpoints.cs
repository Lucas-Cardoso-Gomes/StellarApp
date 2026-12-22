using AstroObservatory.Data;
using AstroObservatory.Models;
using AstroObservatory.Services;

namespace AstroObservatory.Endpoints;

public static class InternalEndpoints
{
    public static void MapInternalEndpoints(this IEndpointRouteBuilder app)
    {
        var group = app.MapGroup("/api/internal")
            .RequireLoopback()
            .RequireInternalToken();

        group.MapPost("/captures/{id}/status", async (
            string id,
            StatusUpdateWebhookDto dto,
            ObservatoryDbContext db,
            AppPaths paths,
            WcsMetaService wcsMeta,
            VersionTracker versions,
            CancellationToken ct) =>
        {
            if (!PathSafety.IsSafeCaptureId(id)) return Results.BadRequest();
            var cap = await db.Captures.FindAsync(new object[] { id }, ct);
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
            if (dto.SolvedRaDeg.HasValue && double.IsFinite(dto.SolvedRaDeg.Value)) cap.SolvedRaDeg = dto.SolvedRaDeg;
            if (dto.SolvedDecDeg.HasValue && double.IsFinite(dto.SolvedDecDeg.Value)) cap.SolvedDecDeg = dto.SolvedDecDeg;
            if (dto.SolvedFovHorizontalDeg.HasValue && double.IsFinite(dto.SolvedFovHorizontalDeg.Value)) cap.SolvedFovHorizontalDeg = dto.SolvedFovHorizontalDeg;
            if (dto.SolvedFovVerticalDeg.HasValue && double.IsFinite(dto.SolvedFovVerticalDeg.Value)) cap.SolvedFovVerticalDeg = dto.SolvedFovVerticalDeg;
            if (dto.SolvedRotationDeg.HasValue && double.IsFinite(dto.SolvedRotationDeg.Value)) cap.SolvedRotationDeg = dto.SolvedRotationDeg;
            if (dto.RmsErrorArcsec.HasValue && double.IsFinite(dto.RmsErrorArcsec.Value)) cap.RmsErrorArcsec = dto.RmsErrorArcsec;
            if (dto.MatchedStars.HasValue) cap.MatchedStars = dto.MatchedStars;
            if (dto.FootprintJson is not null) cap.FootprintJson = dto.FootprintJson;

            // Validate WcsJsonPath resolves strictly inside data/solved; ignore otherwise
            if (!string.IsNullOrWhiteSpace(dto.WcsJsonPath) &&
                PathSafety.IsPathInside(paths.SolvedDirFull, dto.WcsJsonPath, out var safeWcsPath))
            {
                cap.WcsJsonPath = safeWcsPath;
            }

            // Only accept a bare allowlisted image filename for PreviewFileName
            if (!string.IsNullOrWhiteSpace(dto.PreviewFileName))
            {
                var barePreview = Path.GetFileName(dto.PreviewFileName.Trim());
                if (string.Equals(barePreview, dto.PreviewFileName.Trim(), StringComparison.Ordinal) &&
                    CaptureStorage.HasAllowedImageExtension(barePreview))
                {
                    cap.PreviewFileName = barePreview;
                }
            }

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

            // Quality / photometry fields (contract §3)
            if (dto.LimitingMag.HasValue && double.IsFinite(dto.LimitingMag.Value))
                cap.LimitingMag = dto.LimitingMag;
            if (dto.SkyBrightnessMagArcsec2.HasValue && double.IsFinite(dto.SkyBrightnessMagArcsec2.Value))
                cap.SkyBrightnessMagArcsec2 = dto.SkyBrightnessMagArcsec2;
            if (dto.PhotometricZeroPoint.HasValue && double.IsFinite(dto.PhotometricZeroPoint.Value))
                cap.PhotometricZeroPoint = dto.PhotometricZeroPoint;
            if (dto.FwhmArcsec.HasValue && double.IsFinite(dto.FwhmArcsec.Value))
                cap.FwhmArcsec = dto.FwhmArcsec;
            if (dto.Elongation.HasValue && double.IsFinite(dto.Elongation.Value))
                cap.Elongation = dto.Elongation;
            if (dto.QualityScore.HasValue && double.IsFinite(dto.QualityScore.Value))
                cap.QualityScore = dto.QualityScore;
            if (dto.DetectedStars.HasValue)
                cap.DetectedStars = dto.DetectedStars;

            await db.SaveChangesAsync(ct);

            wcsMeta.Invalidate(id);
            versions.BumpCaptures();

            return Results.Ok(new { updated = id, status = cap.Status });
        });
    }
}
