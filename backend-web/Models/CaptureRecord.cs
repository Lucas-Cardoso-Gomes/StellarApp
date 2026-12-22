using System.ComponentModel.DataAnnotations;

namespace AstroObservatory.Models;

public class CaptureRecord
{
    [Key]
    [MaxLength(64)]
    public string CaptureId { get; set; } = string.Empty;

    public DateTime CreatedUtc { get; set; } = DateTime.UtcNow;

    [MaxLength(32)]
    public string Status { get; set; } = "PENDING"; // PENDING | SOLVING_WCS | BLENDING_MOSAIC | GENERATING_TILES | COMPLETED | FAILED

    public string? ErrorMessage { get; set; }

    public bool IsBlindSolve { get; set; }

    [MaxLength(16)]
    public string? SolveMode { get; set; } // GUIDED | BLIND | FAILED

    [MaxLength(256)]
    public string ImageFileName { get; set; } = "stacked_linear.tiff";

    [MaxLength(256)]
    public string PreviewFileName { get; set; } = "preview_stretched.jpg";

    public bool HasTelemetry { get; set; }

    public string? TelemetryJson { get; set; }

    [MaxLength(64)]
    public string? TimestampUtc { get; set; }

    [MaxLength(128)]
    public string? DeviceModel { get; set; }

    public double? Latitude { get; set; }
    public double? Longitude { get; set; }
    public double? AltitudeM { get; set; }

    public double? AzimuthTrueDeg { get; set; }
    public double? AltitudeDeg { get; set; }
    public double? RollDeg { get; set; }

    public double? FovHorizontalDeg { get; set; }
    public double? FovVerticalDeg { get; set; }

    public int? FrameCount { get; set; }
    public double? SingleExposureSec { get; set; }
    public double? TotalIntegrationSec { get; set; }
    public int? Iso { get; set; }

    [MaxLength(32)]
    public string? ExposureSource { get; set; } // TELEMETRY | EXIF | XMP | METADATA | NONE

    // Solved astrometry (WCS)
    public double? SolvedRaDeg { get; set; }
    public double? SolvedDecDeg { get; set; }
    public double? SolvedFovHorizontalDeg { get; set; }
    public double? SolvedFovVerticalDeg { get; set; }
    public double? SolvedRotationDeg { get; set; }
    public double? RmsErrorArcsec { get; set; }
    public int? MatchedStars { get; set; }

    public string? FootprintJson { get; set; }
    public string? WcsJsonPath { get; set; }

    // Quality / photometry (contract §3) — filled by the Python engine COMPLETED webhook when computable
    public double? LimitingMag { get; set; }
    public double? SkyBrightnessMagArcsec2 { get; set; }
    public double? PhotometricZeroPoint { get; set; }
    public double? FwhmArcsec { get; set; }
    public double? Elongation { get; set; }
    public double? QualityScore { get; set; }
    public int? DetectedStars { get; set; }

    // Mosaic layer composition settings
    public int LayerOrder { get; set; } = 0;       // Higher value renders on top
    public double Opacity { get; set; } = 1.0;     // 0.0..1.0 overlap opacity (1 - transparency)
    public bool IsVisible { get; set; } = true;    // Whether capture is included in mosaic
    public double FeatherPct { get; set; } = 8.0;  // Edge feather width as % of short side (0..30)
}
