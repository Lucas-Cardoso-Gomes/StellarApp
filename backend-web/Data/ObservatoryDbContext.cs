using AstroObservatory.Models;
using Microsoft.EntityFrameworkCore;

namespace AstroObservatory.Data;

public class ObservatoryDbContext : DbContext
{
    public ObservatoryDbContext(DbContextOptions<ObservatoryDbContext> options) : base(options)
    {
    }

    public DbSet<CaptureRecord> Captures => Set<CaptureRecord>();
}
