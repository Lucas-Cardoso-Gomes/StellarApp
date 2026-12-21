namespace AstroObservatory.Models;

public class StatusUpdateWebhookDto
{
    public string? Status { get; set; }
    public string? ErrorMessage { get; set; }
    public string? SolveMode { get; set; }
    public bool? IsBlindSolve { get; set; }
    public double? SolvedRaDeg { get; set; }
    public double? SolvedDecDeg { get; set; }
    public double? SolvedFovHorizontalDeg { get; set; }
    public double? SolvedFovVerticalDeg { get; set; }
    public double? SolvedRotationDeg { get; set; }
    public double? RmsErrorArcsec { get; set; }
    public int? MatchedStars { get; set; }
    public string? FootprintJson { get; set; }
    public string? WcsJsonPath { get; set; }
    public string? PreviewFileName { get; set; }
    public double? SingleExposureSec { get; set; }
    public double? TotalIntegrationSec { get; set; }
    public string? ExposureSource { get; set; }
    public int? Iso { get; set; }
    public string? DeviceModel { get; set; }

    // Quality / photometry (contract §3)
    public double? LimitingMag { get; set; }
    public double? SkyBrightnessMagArcsec2 { get; set; }
    public double? PhotometricZeroPoint { get; set; }
    public double? FwhmArcsec { get; set; }
    public double? Elongation { get; set; }
    public double? QualityScore { get; set; }
    public int? DetectedStars { get; set; }
}

public class HardwareStatusDto
{
    public string RequestedMode { get; set; } = "auto";
    public string ActiveBackend { get; set; } = "cpu";
    public bool UsingGpu { get; set; }
    public bool GpuAvailable { get; set; }
    public string DeviceName { get; set; } = "CPU";
    public string DeviceVendor { get; set; } = "CPU";
    public string DriverVersion { get; set; } = string.Empty;
    public string OpenClVersion { get; set; } = string.Empty;
    public int ComputeUnits { get; set; }
    public int GlobalMemMb { get; set; }
    public int MaxAllocMb { get; set; }
    public bool HostUnifiedMemory { get; set; }
    public string HardwareProfile { get; set; } = string.Empty;
    public int StripRows { get; set; }
    public int RecommendedCpuWorkers { get; set; }
    public string TuningSummary { get; set; } = string.Empty;
    public int CpuThreads { get; set; }
    public bool FallbackActive { get; set; }
    public string? FallbackReason { get; set; }
    public int GpuOpsCount { get; set; }
    public int CpuFallbackOpsCount { get; set; }
}

public class SetHardwareModeRequestDto
{
    public string Mode { get; set; } = "auto";
}

public class ReprocessStatusDto
{
    public string State { get; set; } = "idle";
    public int JobId { get; set; }
    public string Phase { get; set; } = string.Empty;
    public int TotalCaptures { get; set; }
    public int ProcessedCaptures { get; set; }
    public int SkippedCaptures { get; set; }
    public int ActiveChunks { get; set; }
    public double SkyCoveragePct { get; set; }
    public long MosaicVersion { get; set; }
    public string? ErrorMessage { get; set; }
    public long? StartedAtMs { get; set; }
    public long? FinishedAtMs { get; set; }
}

public class ObservatoryStatsDto
{
    public int TotalCaptures { get; set; }
    public int CompletedCaptures { get; set; }
    public int ProcessingCaptures { get; set; }
    public int FailedCaptures { get; set; }
    public double TotalIntegrationSec { get; set; }
    public int WithExposureCaptures { get; set; }
    public int MissingExposureCaptures { get; set; }
    public double SkyCoveragePct { get; set; }
    public double SkyCoverageSqDeg { get; set; }
    public int ActiveChunks { get; set; }
    public long MosaicVersion { get; set; }
    public bool PythonEngineOnline { get; set; }
    public bool EngineBusy { get; set; }
    public string? ActiveJob { get; set; }
    public HardwareStatusDto? Hardware { get; set; }
    public ReprocessStatusDto? ReprocessStatus { get; set; }
    public List<string> LocalLanUrls { get; set; } = new();
}

public class CaptureLayerConfigItemDto
{
    public string CaptureId { get; set; } = string.Empty;
    public int? LayerOrder { get; set; }
    public double? Opacity { get; set; }
    public bool? IsVisible { get; set; }
    public double? FeatherPct { get; set; }
}

public class UpdateCaptureLayersRequestDto
{
    public List<CaptureLayerConfigItemDto> Layers { get; set; } = new();
    public bool Reprocess { get; set; } = true;
    public List<string>? ResolvePairKeys { get; set; }
}

public class OverlapPairKeyItemDto
{
    public string CaptureIdA { get; set; } = string.Empty;
    public string CaptureIdB { get; set; } = string.Empty;
}

public class OverlapResolutionRequestDto
{
    public List<string>? PairKeys { get; set; }
    public List<OverlapPairKeyItemDto>? Pairs { get; set; }
}

public class AuthPasswordRequestDto
{
    public string? Password { get; set; }
    public string? SetupToken { get; set; }
}

public class ChangePasswordRequestDto
{
    public string? CurrentPassword { get; set; }
    public string? NewPassword { get; set; }
}

public class CaptureTechnicalMetadataDto
{
    public string? FileFormat { get; set; }
    public long? FileSizeBytes { get; set; }
    public int? ImageWidth { get; set; }
    public int? ImageHeight { get; set; }
    public double? Megapixels { get; set; }
    public int? BitsPerSample { get; set; }
    public double? FNumber { get; set; }
    public double? FocalLengthMm { get; set; }
    public int? FocalLength35mm { get; set; }
    public string? Software { get; set; }
    public string CapturedAt { get; set; } = string.Empty;
    public string DateSource { get; set; } = "IMPORT";
    public double? AzimuthTrueDeg { get; set; }
    public double? AltitudeDeg { get; set; }
    public double? RollDeg { get; set; }
    public double? TelemetryFovHorizontalDeg { get; set; }
    public double? TelemetryFovVerticalDeg { get; set; }
    public double? SolvedDiagonalDeg { get; set; }
    public double? SkyAreaSqDeg { get; set; }
    public double? PixelScaleArcsec { get; set; }
    public double? RmsErrorPixels { get; set; }
    public string? WcsProjection { get; set; }
    public int? SipOrder { get; set; }
    public int? WcsImageWidth { get; set; }
    public int? WcsImageHeight { get; set; }
    public double? CrpixX { get; set; }
    public double? CrpixY { get; set; }
    public double[][]? CdMatrix { get; set; }
    public double[]? ASip { get; set; }
    public double[]? BSip { get; set; }
    public double? SipNorm { get; set; }

    // Quality / photometry (contract §3) — exposed in both public and admin capture DTOs
    public double? LimitingMag { get; set; }
    public double? SkyBrightnessMagArcsec2 { get; set; }
    public double? PhotometricZeroPoint { get; set; }
    public double? FwhmArcsec { get; set; }
    public double? Elongation { get; set; }
    public double? QualityScore { get; set; }
    public int? DetectedStars { get; set; }
}

public class CapturePublicDetailDto : CaptureTechnicalMetadataDto
{
    public string CaptureId { get; set; } = string.Empty;
    public DateTime CreatedUtc { get; set; }
    public string Status { get; set; } = string.Empty;
    public bool IsBlindSolve { get; set; }
    public string? SolveMode { get; set; }
    public string ImageFileName { get; set; } = string.Empty;
    public string PreviewFileName { get; set; } = string.Empty;
    public bool HasTelemetry { get; set; }
    public string? TimestampUtc { get; set; }
    public string? DeviceModel { get; set; }
    public double? FovHorizontalDeg { get; set; }
    public double? FovVerticalDeg { get; set; }
    public int? FrameCount { get; set; }
    public double? SingleExposureSec { get; set; }
    public double? TotalIntegrationSec { get; set; }
    public int? Iso { get; set; }
    public string? ExposureSource { get; set; }
    public double? SolvedRaDeg { get; set; }
    public double? SolvedDecDeg { get; set; }
    public double? SolvedFovHorizontalDeg { get; set; }
    public double? SolvedFovVerticalDeg { get; set; }
    public double? SolvedRotationDeg { get; set; }
    public double? RmsErrorArcsec { get; set; }
    public int? MatchedStars { get; set; }
    public string? FootprintJson { get; set; }
    public bool IsVisible { get; set; } = true;
}

public class CaptureListItemDto : CaptureTechnicalMetadataDto
{
    public string CaptureId { get; set; } = string.Empty;
    public DateTime CreatedUtc { get; set; }
    public string Status { get; set; } = string.Empty;
    public string? ErrorMessage { get; set; }
    public bool IsBlindSolve { get; set; }
    public string? SolveMode { get; set; }
    public string ImageFileName { get; set; } = string.Empty;
    public string PreviewFileName { get; set; } = string.Empty;
    public bool HasTelemetry { get; set; }
    public string? TimestampUtc { get; set; }
    public string? DeviceModel { get; set; }
    public int? FrameCount { get; set; }
    public double? SingleExposureSec { get; set; }
    public double? TotalIntegrationSec { get; set; }
    public string? ExposureSource { get; set; }
    public int? Iso { get; set; }
    public double? SolvedRaDeg { get; set; }
    public double? SolvedDecDeg { get; set; }
    public double? SolvedFovHorizontalDeg { get; set; }
    public double? SolvedFovVerticalDeg { get; set; }
    public double? SolvedRotationDeg { get; set; }
    public double? RmsErrorArcsec { get; set; }
    public int? MatchedStars { get; set; }
    public string? FootprintJson { get; set; }
    public int LayerOrder { get; set; }
    public double Opacity { get; set; }
    public bool IsVisible { get; set; }
    public double FeatherPct { get; set; }
}

public class CaptureAdminDetailDto : CaptureListItemDto
{
    public string? TelemetryJson { get; set; }
    public double? Latitude { get; set; }
    public double? Longitude { get; set; }
    public double? AltitudeM { get; set; }
    public double? FovHorizontalDeg { get; set; }
    public double? FovVerticalDeg { get; set; }
    public string? WcsJsonPath { get; set; }
}

public class BatchDeleteCapturesRequestDto
{
    public List<string> CaptureIds { get; set; } = new();
    public bool Reprocess { get; set; } = true;
}

public class DuplicateMemberDto
{
    public CaptureListItemDto Capture { get; set; } = new();
    public string RecommendedAction { get; set; } = "DELETE"; // KEEP | DELETE
    public double QualityScore { get; set; }
    public string RecommendationReason { get; set; } = string.Empty;
    public string MatchKind { get; set; } = string.Empty;
    public string MatchBadge { get; set; } = string.Empty;
    public double SimilarityPct { get; set; }
    public double? VisualSimilarityPct { get; set; }
    public double? SkyOverlapPct { get; set; }
    public double? CenterSepDeg { get; set; }
    public bool ExactSha256Match { get; set; }
    public long DiskSizeBytes { get; set; }
    public string? Sha256Short { get; set; }
}

public class DuplicateGroupDto
{
    public int GroupId { get; set; }
    public string PrimaryKind { get; set; } = string.Empty;
    public string PrimaryBadge { get; set; } = string.Empty;
    public double MaxSimilarityPct { get; set; }
    public string RecommendedKeepId { get; set; } = string.Empty;
    public long ReclaimableBytes { get; set; }
    public List<DuplicateMemberDto> Members { get; set; } = new();
}

public class DuplicateScanResultDto
{
    public string Mode { get; set; } = "exact";
    public bool PerceptualEngineActive { get; set; }
    public int TotalCapturesScanned { get; set; }
    public int DuplicateGroupCount { get; set; }
    public int RemovableCapturesCount { get; set; }
    public long ReclaimableBytes { get; set; }
    public List<DuplicateGroupDto> Groups { get; set; } = new();
}
