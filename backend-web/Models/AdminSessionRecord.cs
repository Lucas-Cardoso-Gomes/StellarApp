using System.ComponentModel.DataAnnotations;

namespace AstroObservatory.Models;

public class AdminSessionRecord
{
    [Key]
    [MaxLength(64)]
    public string SessionId { get; set; } = string.Empty;

    public DateTime CreatedUtc { get; set; } = DateTime.UtcNow;

    public DateTime ExpiresUtc { get; set; } = DateTime.UtcNow;
}
