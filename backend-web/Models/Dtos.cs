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
}

public class ObservatoryStatsDto
{
    public int TotalCaptures { get; set; }
    public int CompletedCaptures { get; set; }
    public int ProcessingCaptures { get; set; }
    public int FailedCaptures { get; set; }
    public double TotalIntegrationSec { get; set; }
    public double SkyCoveragePct { get; set; }
    public double SkyCoverageSqDeg { get; set; }
    public int ActiveChunks { get; set; }
    public List<string> LocalLanUrls { get; set; } = new();
}
