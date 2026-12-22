using AstroObservatory.Models;

namespace AstroObservatory.Services;

/// <summary>Maps <see cref="CaptureRecord"/> + cached technical metadata to the public/admin capture DTOs.</summary>
public static class CaptureDtoMapper
{
    public static double? ComputeSkyAreaSqDeg(CaptureRecord cap)
    {
        if (cap.SolvedRaDeg.HasValue && cap.SolvedDecDeg.HasValue)
        {
            var raw = SphericalGeometry.ParseFootprint(cap.FootprintJson);
            if (raw is not null)
            {
                var verts = raw.Select(p => SphericalGeometry.RaDecToUnitVec(p.Ra, p.Dec)).ToList();
                var v0 = SphericalGeometry.RaDecToUnitVec(cap.SolvedRaDeg.Value, cap.SolvedDecDeg.Value);
                double sumSr = 0.0;
                int n = verts.Count;
                for (int i = 0; i < n; i++)
                {
                    var v1 = verts[i];
                    var v2 = verts[(i + 1) % n];
                    double det = SphericalGeometry.Vec3.Dot(v0, SphericalGeometry.Vec3.Cross(v1, v2));
                    double d01 = SphericalGeometry.Vec3.Dot(v0, v1);
                    double d12 = SphericalGeometry.Vec3.Dot(v1, v2);
                    double d20 = SphericalGeometry.Vec3.Dot(v2, v0);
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

        if (cap.SolvedFovHorizontalDeg.HasValue && cap.SolvedFovVerticalDeg.HasValue)
        {
            double fallback = cap.SolvedFovHorizontalDeg.Value * cap.SolvedFovVerticalDeg.Value;
            if (double.IsFinite(fallback) && fallback > 0)
                return Math.Round(fallback, 2);
        }

        return null;
    }

    public static void PopulateTechnicalMeta(CaptureTechnicalMetadataDto dto, CaptureRecord cap, CachedTechnicalMeta cached)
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

        // Quality / photometry (contract §3)
        dto.LimitingMag = cap.LimitingMag;
        dto.SkyBrightnessMagArcsec2 = cap.SkyBrightnessMagArcsec2;
        dto.PhotometricZeroPoint = cap.PhotometricZeroPoint;
        dto.FwhmArcsec = cap.FwhmArcsec;
        dto.Elongation = cap.Elongation;
        dto.QualityScore = cap.QualityScore;
        dto.DetectedStars = cap.DetectedStars;
    }

    public static CaptureListItemDto BuildListItem(CaptureRecord cap, CachedTechnicalMeta cached, bool isAdmin)
    {
        var dto = new CaptureListItemDto();
        FillListItem(dto, cap, cached, isAdmin);
        PopulateTechnicalMeta(dto, cap, cached);
        return dto;
    }

    private static void FillListItem(CaptureListItemDto dto, CaptureRecord cap, CachedTechnicalMeta cached, bool isAdmin)
    {
        dto.CaptureId = cap.CaptureId;
        dto.CreatedUtc = cap.CreatedUtc;
        dto.Status = cap.Status;
        dto.ErrorMessage = isAdmin ? cap.ErrorMessage : null;
        dto.IsBlindSolve = cap.IsBlindSolve;
        dto.SolveMode = cap.SolveMode;
        dto.ImageFileName = cap.ImageFileName;
        dto.PreviewFileName = cap.PreviewFileName;
        dto.HasTelemetry = cap.HasTelemetry;
        dto.TimestampUtc = cap.TimestampUtc;
        dto.DeviceModel = cap.DeviceModel ?? cached.ImageMeta.DeviceModel;
        dto.FrameCount = cap.FrameCount;
        dto.SingleExposureSec = cap.SingleExposureSec;
        dto.TotalIntegrationSec = cap.TotalIntegrationSec;
        dto.ExposureSource = cap.ExposureSource;
        dto.Iso = cap.Iso ?? cached.ImageMeta.Iso;
        dto.SolvedRaDeg = cap.SolvedRaDeg;
        dto.SolvedDecDeg = cap.SolvedDecDeg;
        dto.SolvedFovHorizontalDeg = cap.SolvedFovHorizontalDeg;
        dto.SolvedFovVerticalDeg = cap.SolvedFovVerticalDeg;
        dto.SolvedRotationDeg = cap.SolvedRotationDeg;
        dto.RmsErrorArcsec = cap.RmsErrorArcsec;
        dto.MatchedStars = cap.MatchedStars;
        dto.FootprintJson = cap.FootprintJson;
        dto.LayerOrder = isAdmin ? cap.LayerOrder : 0;
        dto.Opacity = isAdmin ? cap.Opacity : 1.0;
        dto.IsVisible = !isAdmin || cap.IsVisible;
        dto.FeatherPct = isAdmin ? cap.FeatherPct : 8.0;
    }

    public static CapturePublicDetailDto BuildPublicDetail(CaptureRecord cap, CachedTechnicalMeta cached)
    {
        var dto = new CapturePublicDetailDto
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
        PopulateTechnicalMeta(dto, cap, cached);
        return dto;
    }

    public static CaptureAdminDetailDto BuildAdminDetail(CaptureRecord cap, CachedTechnicalMeta cached)
    {
        var dto = new CaptureAdminDetailDto();
        FillListItem(dto, cap, cached, isAdmin: true);
        dto.TelemetryJson = cap.TelemetryJson;
        dto.Latitude = cap.Latitude;
        dto.Longitude = cap.Longitude;
        dto.AltitudeM = cap.AltitudeM;
        dto.FovHorizontalDeg = cap.FovHorizontalDeg;
        dto.FovVerticalDeg = cap.FovVerticalDeg;
        dto.WcsJsonPath = cap.WcsJsonPath;
        PopulateTechnicalMeta(dto, cap, cached);
        return dto;
    }
}
