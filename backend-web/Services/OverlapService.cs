using AstroObservatory.Data;
using AstroObservatory.Models;
using Microsoft.EntityFrameworkCore;

namespace AstroObservatory.Services;

/// <summary>Overlap pair bookkeeping (resolved pairs) and the SQLite footprint fallback when Python is offline.</summary>
public static class OverlapService
{
    public static string CanonicalPairKey(string idA, string idB)
    {
        var a = idA.Trim();
        var b = idB.Trim();
        return string.CompareOrdinal(a, b) <= 0 ? $"{a}|{b}" : $"{b}|{a}";
    }

    public static List<(string PairKey, string IdA, string IdB)> ParseCanonicalPairs(
        IEnumerable<string>? pairKeys,
        IEnumerable<OverlapPairKeyItemDto>? pairs)
    {
        var result = new Dictionary<string, (string PairKey, string IdA, string IdB)>(StringComparer.Ordinal);
        if (pairKeys is not null)
        {
            foreach (var raw in pairKeys)
            {
                if (string.IsNullOrWhiteSpace(raw)) continue;
                var parts = raw.Split('|', 2, StringSplitOptions.TrimEntries);
                if (parts.Length != 2 || string.IsNullOrWhiteSpace(parts[0]) || string.IsNullOrWhiteSpace(parts[1]) || parts[0] == parts[1])
                    continue;
                var key = CanonicalPairKey(parts[0], parts[1]);
                var sorted = key.Split('|', 2);
                result[key] = (key, sorted[0], sorted[1]);
            }
        }
        if (pairs is not null)
        {
            foreach (var p in pairs)
            {
                if (p is null || string.IsNullOrWhiteSpace(p.CaptureIdA) || string.IsNullOrWhiteSpace(p.CaptureIdB))
                    continue;
                var a = p.CaptureIdA.Trim();
                var b = p.CaptureIdB.Trim();
                if (a == b) continue;
                var key = CanonicalPairKey(a, b);
                var sorted = key.Split('|', 2);
                result[key] = (key, sorted[0], sorted[1]);
            }
        }
        return result.Values.ToList();
    }

    public static async Task<int> UpsertResolvedPairsAsync(
        ObservatoryDbContext db,
        List<(string PairKey, string IdA, string IdB)> items)
    {
        if (items.Count == 0) return 0;
        var keys = items.Select(x => x.PairKey).ToList();
        var existing = await db.ResolvedOverlaps
            .Where(r => keys.Contains(r.PairKey))
            .ToDictionaryAsync(r => r.PairKey);

        var now = DateTime.UtcNow;
        int addedOrUpdated = 0;
        foreach (var (pairKey, idA, idB) in items)
        {
            if (existing.TryGetValue(pairKey, out var rec))
            {
                rec.ResolvedUtc = now;
            }
            else
            {
                db.ResolvedOverlaps.Add(new ResolvedOverlapRecord
                {
                    PairKey = pairKey,
                    CaptureIdA = idA,
                    CaptureIdB = idB,
                    ResolvedUtc = now
                });
            }
            addedOrUpdated++;
        }
        return addedOrUpdated;
    }

    /// <summary>Computes overlaps directly from solved footprints (gnomonic projection + grid sampling).</summary>
    public static object ComputeFallback(List<CaptureRecord> caps, HashSet<string> resolvedSet)
    {
        var pairs = new List<object>();
        var fallbackResolvedKeys = new List<string>();
        var adj = caps.ToDictionary(c => c.CaptureId, _ => new HashSet<string>());

        for (int i = 0; i < caps.Count; i++)
        {
            for (int j = i + 1; j < caps.Count; j++)
            {
                var a = caps[i];
                var b = caps[j];
                double raA = a.SolvedRaDeg!.Value, decA = a.SolvedDecDeg!.Value;
                double raB = b.SolvedRaDeg!.Value, decB = b.SolvedDecDeg!.Value;
                double radA = 0.5 * Math.Sqrt(Math.Pow(a.SolvedFovHorizontalDeg ?? 60, 2) + Math.Pow(a.SolvedFovVerticalDeg ?? 45, 2));
                double radB = 0.5 * Math.Sqrt(Math.Pow(b.SolvedFovHorizontalDeg ?? 60, 2) + Math.Pow(b.SolvedFovVerticalDeg ?? 45, 2));
                double sep = SphericalGeometry.AngularSepDeg(raA, decA, raB, decB);
                if (sep > radA + radB + 4.0) continue;

                // Midpoint unit vector on sphere
                var va = SphericalGeometry.RaDecToUnitVec(raA, decA);
                var vb = SphericalGeometry.RaDecToUnitVec(raB, decB);
                double mx = va.X + vb.X, my = va.Y + vb.Y, mz = va.Z + vb.Z;
                double mLen = Math.Sqrt(mx * mx + my * my + mz * mz);
                if (mLen < 1e-6) continue;
                double cRa = ((Math.Atan2(my, mx) * SphericalGeometry.Rad2Deg) % 360.0 + 360.0) % 360.0;
                double cDec = Math.Asin(Math.Clamp(mz / mLen, -1.0, 1.0)) * SphericalGeometry.Rad2Deg;

                var polyA = SphericalGeometry.ProjectFootprintGnomonic(a.FootprintJson, cRa, cDec);
                var polyB = SphericalGeometry.ProjectFootprintGnomonic(b.FootprintJson, cRa, cDec);
                if (polyA is null || polyB is null) continue;

                double minX = Math.Min(polyA.Min(p => p.X), polyB.Min(p => p.X));
                double maxX = Math.Max(polyA.Max(p => p.X), polyB.Max(p => p.X));
                double minY = Math.Min(polyA.Min(p => p.Y), polyB.Min(p => p.Y));
                double maxY = Math.Max(polyA.Max(p => p.Y), polyB.Max(p => p.Y));

                const int gridN = 24;
                int cntA = 0, cntB = 0, cntBoth = 0;
                for (int gy = 0; gy < gridN; gy++)
                {
                    double py = minY + (maxY - minY) * (gy + 0.5) / gridN;
                    for (int gx = 0; gx < gridN; gx++)
                    {
                        double px = minX + (maxX - minX) * (gx + 0.5) / gridN;
                        bool inA = SphericalGeometry.PointInPolygon2D(px, py, polyA);
                        bool inB = SphericalGeometry.PointInPolygon2D(px, py, polyB);
                        if (inA) cntA++;
                        if (inB) cntB++;
                        if (inA && inB) cntBoth++;
                    }
                }
                if (cntBoth == 0 || cntA == 0 || cntB == 0) continue;

                double pctA = Math.Round(100.0 * cntBoth / cntA, 1);
                double pctB = Math.Round(100.0 * cntBoth / cntB, 1);
                if (Math.Max(pctA, pctB) < 1.0) continue;

                adj[a.CaptureId].Add(b.CaptureId);
                adj[b.CaptureId].Add(a.CaptureId);
                var fbKey = CanonicalPairKey(a.CaptureId, b.CaptureId);
                if (resolvedSet.Contains(fbKey)) fallbackResolvedKeys.Add(fbKey);
                pairs.Add(new
                {
                    captureIdA = a.CaptureId,
                    captureIdB = b.CaptureId,
                    overlapPctOfA = pctA,
                    overlapPctOfB = pctB,
                    maxOverlapPct = Math.Max(pctA, pctB),
                    overlapCenterRa = Math.Round(cRa, 4),
                    overlapCenterDec = Math.Round(cDec, 4),
                    combinedFovDeg = Math.Round(Math.Min(140.0, sep + Math.Max(radA, radB) * 2.0), 2)
                });
            }
        }

        var visited = new HashSet<string>();
        var groups = new List<object>();
        int groupIdx = 1;
        foreach (var cap in caps)
        {
            if (visited.Contains(cap.CaptureId) || adj[cap.CaptureId].Count == 0) continue;
            var comp = new List<string>();
            var queue = new Queue<string>();
            queue.Enqueue(cap.CaptureId);
            visited.Add(cap.CaptureId);
            while (queue.Count > 0)
            {
                var cur = queue.Dequeue();
                comp.Add(cur);
                foreach (var nb in adj[cur])
                {
                    if (visited.Add(nb)) queue.Enqueue(nb);
                }
            }
            groups.Add(new { groupId = groupIdx++, captureIds = comp });
        }

        return new
        {
            pairs,
            groups,
            source = "footprint_fallback",
            resolvedPairKeys = fallbackResolvedKeys,
            resolvedCount = fallbackResolvedKeys.Count,
            pendingCount = Math.Max(0, pairs.Count - fallbackResolvedKeys.Count)
        };
    }
}
