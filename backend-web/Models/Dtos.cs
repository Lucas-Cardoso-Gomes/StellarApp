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
