using System.ComponentModel.DataAnnotations;

namespace AstroObservatory.Models;

public class CelestialBody
{
    [Key]
    public string Id { get; set; } = string.Empty; // moon | jupiter | saturn | mars

    public string Name { get; set; } = string.Empty;

    public string Type { get; set; } = "Solid"; // Solid | GasGiant

    public double RadiusKm { get; set; }

    public string? MosaicTextureUrl { get; set; }

    public double CoveragePercent { get; set; }

    public DateTime UpdatedAt { get; set; } = DateTime.UtcNow;
}

public class PlanetaryCapture
{
    [Key]
    public string Id { get; set; } = Guid.NewGuid().ToString();

    public string BodyId { get; set; } = string.Empty;

    public string FileName { get; set; } = string.Empty;

    public DateTime CapturedAtUtc { get; set; } = DateTime.UtcNow;

    public string? TelescopeOptics { get; set; }

    public string Status { get; set; } = "Pending"; // Pending | Processing | Completed | Failed

    public string? ErrorMessage { get; set; }

    public double? SubsolarLat { get; set; }

    public double? SubsolarLon { get; set; }

    public double? LibrationLat { get; set; }

    public double? LibrationLon { get; set; }

    public string? LayerTextureUrl { get; set; }
}

public class SurfaceFeature
{
    [Key]
    public int Id { get; set; }

    public string BodyId { get; set; } = string.Empty;

    public string Name { get; set; } = string.Empty;

    public string FeatureType { get; set; } = "Crater";

    public double Latitude { get; set; }

    public double Longitude { get; set; }

    public double DiameterKm { get; set; }
}

public class PlanetaryWebhookDto
{
    public string? CaptureId { get; set; }
    public string? BodyId { get; set; }
    public string? Status { get; set; }
    public string? ErrorMessage { get; set; }
    public double? SubsolarLat { get; set; }
    public double? SubsolarLon { get; set; }
    public double? LibrationLat { get; set; }
    public double? LibrationLon { get; set; }
    public string? LayerTextureUrl { get; set; }
    public string? MosaicTextureUrl { get; set; }
    public double? CoveragePercent { get; set; }
    public double? PositionAngleDeg { get; set; }
    public double? IlluminatedFraction { get; set; }
    public double? DiskRadiusPx { get; set; }
    public int? MatchedFeatures { get; set; }
}
