using AstroObservatory.Models;
using Microsoft.EntityFrameworkCore;

namespace AstroObservatory.Data;

public class ObservatoryDbContext : DbContext
{
    public ObservatoryDbContext(DbContextOptions<ObservatoryDbContext> options) : base(options)
    {
    }

    public DbSet<CaptureRecord> Captures => Set<CaptureRecord>();
    public DbSet<ResolvedOverlapRecord> ResolvedOverlaps => Set<ResolvedOverlapRecord>();
    public DbSet<AdminSettingRecord> AdminSettings => Set<AdminSettingRecord>();
    public DbSet<CelestialBody> CelestialBodies => Set<CelestialBody>();
    public DbSet<PlanetaryCapture> PlanetaryCaptures => Set<PlanetaryCapture>();
    public DbSet<SurfaceFeature> SurfaceFeatures => Set<SurfaceFeature>();
}
