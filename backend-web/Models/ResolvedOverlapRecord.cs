using System.ComponentModel.DataAnnotations;

namespace AstroObservatory.Models;

public class ResolvedOverlapRecord
{
    [Key]
    [MaxLength(140)]
    public string PairKey { get; set; } = string.Empty;

    [MaxLength(64)]
    public string CaptureIdA { get; set; } = string.Empty;

    [MaxLength(64)]
    public string CaptureIdB { get; set; } = string.Empty;

    public DateTime ResolvedUtc { get; set; } = DateTime.UtcNow;
}
