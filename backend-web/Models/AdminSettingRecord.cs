using System.ComponentModel.DataAnnotations;

namespace AstroObservatory.Models;

public class AdminSettingRecord
{
    [Key]
    [MaxLength(64)]
    public string Key { get; set; } = string.Empty;

    public string Value { get; set; } = string.Empty;

    public DateTime UpdatedUtc { get; set; } = DateTime.UtcNow;
}
