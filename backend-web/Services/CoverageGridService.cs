using System.Collections.Concurrent;
using AstroObservatory.Data;
using Microsoft.EntityFrameworkCore;

namespace AstroObservatory.Services;

public sealed record CoverageGridResultDto(int RaCells, int DecCells, float[] Cells);

/// <summary>
/// Computes and caches the spherical sky coverage grid (<c>GET /api/coverage/grid</c>, contract §5).
/// Invalidates automatically whenever <see cref="VersionTracker.CapturesVersion"/> changes.
/// </summary>
public sealed class CoverageGridService
{
    private readonly VersionTracker _versions;
    private readonly ConcurrentDictionary<(int RaCells, int DecCells), (long Version, CoverageGridResultDto Result)> _cache = new();

    public CoverageGridService(VersionTracker versions)
    {
        _versions = versions;
    }

    public async Task<CoverageGridResultDto> GetGridAsync(
        ObservatoryDbContext db,
        int raCells,
        int decCells,
        CancellationToken ct = default)
    {
        int rCells = Math.Clamp(raCells, 8, 360);
        int dCells = Math.Clamp(decCells, 4, 180);
        long ver = _versions.CapturesVersion;

        if (_cache.TryGetValue((rCells, dCells), out var cached) && cached.Version == ver)
        {
            return cached.Result;
        }

        var rows = await db.Captures
            .AsNoTracking()
            .Where(c => c.Status == "COMPLETED" && c.IsVisible && c.FootprintJson != null)
            .Select(c => new
            {
                c.FootprintJson,
                c.TotalIntegrationSec,
                c.SolvedRaDeg,
                c.SolvedDecDeg
            })
            .ToListAsync(ct);

        var footprints = new List<PreparedFootprint>(rows.Count);
        foreach (var row in rows)
        {
            var pts = SphericalGeometry.ParseFootprint(row.FootprintJson);
            if (pts is null || pts.Count < 3) continue;

            var poly = new SphericalGeometry.Vec3[pts.Count];
            double sx = 0, sy = 0, sz = 0;
            for (int i = 0; i < pts.Count; i++)
            {
                var v = SphericalGeometry.RaDecToUnitVec(pts[i].Ra, pts[i].Dec);
                poly[i] = v;
                sx += v.X;
                sy += v.Y;
                sz += v.Z;
            }

            SphericalGeometry.Vec3 center;
            if (row.SolvedRaDeg.HasValue && row.SolvedDecDeg.HasValue &&
                double.IsFinite(row.SolvedRaDeg.Value) && double.IsFinite(row.SolvedDecDeg.Value))
            {
                center = SphericalGeometry.RaDecToUnitVec(row.SolvedRaDeg.Value, row.SolvedDecDeg.Value);
            }
            else
            {
                double len = Math.Sqrt(sx * sx + sy * sy + sz * sz);
                if (len < 1e-6) continue;
                center = new SphericalGeometry.Vec3(sx / len, sy / len, sz / len);
            }

            // Bounding cone cos(maxRadius) for fast reject and antipode exclusion
            double minDot = 1.0;
            for (int i = 0; i < poly.Length; i++)
            {
                double dot = SphericalGeometry.Vec3.Dot(center, poly[i]);
                if (dot < minDot) minDot = dot;
            }
            // Small safety margin for geodesic edges slightly bowing outward
            double cosBound = Math.Max(-0.999, minDot - 0.05);

            // Use exact integration seconds if known; fallback to 1s so covered cells are > 0
            double weightSec = row.TotalIntegrationSec.HasValue &&
                               double.IsFinite(row.TotalIntegrationSec.Value) &&
                               row.TotalIntegrationSec.Value > 0
                ? row.TotalIntegrationSec.Value
                : 1.0;

            footprints.Add(new PreparedFootprint(poly, center, cosBound, weightSec));
        }

        var cells = new float[rCells * dCells];
        if (footprints.Count > 0)
        {
            double dRa = 360.0 / rCells;
            double dDec = 180.0 / dCells;

            for (int rowIdx = 0; rowIdx < dCells; rowIdx++)
            {
                double dec = 90.0 - (rowIdx + 0.5) * dDec;
                double decRad = dec * SphericalGeometry.Deg2Rad;
                double cosDec = Math.Cos(decRad);
                double sinDec = Math.Sin(decRad);

                int rowOffset = rowIdx * rCells;
                for (int colIdx = 0; colIdx < rCells; colIdx++)
                {
                    double ra = (colIdx + 0.5) * dRa;
                    double raRad = ra * SphericalGeometry.Deg2Rad;
                    var p = new SphericalGeometry.Vec3(
                        cosDec * Math.Cos(raRad),
                        cosDec * Math.Sin(raRad),
                        sinDec);

                    double totalSec = 0.0;
                    for (int f = 0; f < footprints.Count; f++)
                    {
                        var fp = footprints[f];
                        if (SphericalGeometry.Vec3.Dot(p, fp.Center) < fp.CosBound)
                            continue;

                        if (SphericalGeometry.PointInSphericalPolygon(in p, fp.Poly))
                        {
                            totalSec += fp.WeightSec;
                        }
                    }

                    if (totalSec > 0.0)
                    {
                        cells[rowOffset + colIdx] = MathF.Round((float)totalSec, 2);
                    }
                }
            }
        }

        var result = new CoverageGridResultDto(rCells, dCells, cells);
        if (_cache.Count > 16)
        {
            _cache.Clear();
        }
        _cache[(rCells, dCells)] = (ver, result);
        return result;
    }

    private sealed record PreparedFootprint(
        SphericalGeometry.Vec3[] Poly,
        SphericalGeometry.Vec3 Center,
        double CosBound,
        double WeightSec);
}
