using System.Text.Json;
using AstroObservatory.Data;
using AstroObservatory.Models;
using AstroObservatory.Services;
using Microsoft.EntityFrameworkCore;

namespace AstroObservatory.Endpoints;

public static class OverlapsEndpoints
{
    public static void MapOverlapsEndpoints(this IEndpointRouteBuilder app)
    {
        var group = app.MapGroup("/api/captures/overlaps").RequireAdmin();

        group.MapGet("/", async (
            ObservatoryDbContext db,
            PythonEngineClient pyClient,
            CancellationToken ct) =>
        {
            var resolvedSet = new HashSet<string>(
                await db.ResolvedOverlaps.AsNoTracking().Select(r => r.PairKey).ToListAsync(ct),
                StringComparer.Ordinal);

            var pyResult = await pyClient.GetOverlapsAsync(ct);
            if (pyResult.HasValue && pyResult.Value.ValueKind == JsonValueKind.Object)
            {
                var root = pyResult.Value;
                var pairsEl = root.TryGetProperty("pairs", out var pEl) && pEl.ValueKind == JsonValueKind.Array
                    ? pEl
                    : default;
                var groupsEl = root.TryGetProperty("groups", out var gEl) && gEl.ValueKind == JsonValueKind.Array
                    ? gEl
                    : default;
                var source = root.TryGetProperty("source", out var sEl) && sEl.ValueKind == JsonValueKind.String
                    ? sEl.GetString()
                    : "wcs_exact";

                int totalPairs = 0;
                var activeResolvedKeys = new List<string>();
                if (pairsEl.ValueKind == JsonValueKind.Array)
                {
                    foreach (var pair in pairsEl.EnumerateArray())
                    {
                        totalPairs++;
                        var idA = pair.TryGetProperty("captureIdA", out var aProp) ? aProp.GetString() : null;
                        var idB = pair.TryGetProperty("captureIdB", out var bProp) ? bProp.GetString() : null;
                        if (!string.IsNullOrWhiteSpace(idA) && !string.IsNullOrWhiteSpace(idB))
                        {
                            var key = OverlapService.CanonicalPairKey(idA, idB);
                            if (resolvedSet.Contains(key)) activeResolvedKeys.Add(key);
                        }
                    }
                }

                return Results.Ok(new
                {
                    pairs = pairsEl.ValueKind == JsonValueKind.Array ? (object)pairsEl : Array.Empty<object>(),
                    groups = groupsEl.ValueKind == JsonValueKind.Array ? (object)groupsEl : Array.Empty<object>(),
                    source,
                    resolvedPairKeys = activeResolvedKeys,
                    resolvedCount = activeResolvedKeys.Count,
                    pendingCount = Math.Max(0, totalPairs - activeResolvedKeys.Count)
                });
            }

            var caps = await db.Captures
                .AsNoTracking()
                .Where(c => c.Status == "COMPLETED" && c.SolvedRaDeg != null && c.SolvedDecDeg != null && c.FootprintJson != null)
                .OrderByDescending(c => c.LayerOrder)
                .ThenByDescending(c => c.CreatedUtc)
                .ToListAsync(ct);

            return Results.Ok(OverlapService.ComputeFallback(caps, resolvedSet));
        });

        group.MapPost("/resolve", async (
            OverlapResolutionRequestDto req,
            ObservatoryDbContext db,
            CancellationToken ct) =>
        {
            var parsed = OverlapService.ParseCanonicalPairs(req.PairKeys, req.Pairs);
            if (parsed.Count == 0)
                return Results.BadRequest(new { error = "Nenhuma combinação válida informada." });

            int count = await OverlapService.UpsertResolvedPairsAsync(db, parsed);
            await db.SaveChangesAsync(ct);
            int totalResolved = await db.ResolvedOverlaps.CountAsync(ct);
            return Results.Ok(new
            {
                resolved = count,
                pairKeys = parsed.Select(x => x.PairKey).ToList(),
                totalResolved
            });
        });

        group.MapPost("/unresolve", async (
            OverlapResolutionRequestDto req,
            ObservatoryDbContext db,
            CancellationToken ct) =>
        {
            var parsed = OverlapService.ParseCanonicalPairs(req.PairKeys, req.Pairs);
            if (parsed.Count == 0)
                return Results.BadRequest(new { error = "Nenhuma combinação válida informada." });

            var keys = parsed.Select(x => x.PairKey).ToList();
            var toRemove = await db.ResolvedOverlaps.Where(r => keys.Contains(r.PairKey)).ToListAsync(ct);
            if (toRemove.Count > 0)
            {
                db.ResolvedOverlaps.RemoveRange(toRemove);
                await db.SaveChangesAsync(ct);
            }
            int totalResolved = await db.ResolvedOverlaps.CountAsync(ct);
            return Results.Ok(new
            {
                unresolved = toRemove.Count,
                pairKeys = toRemove.Select(r => r.PairKey).ToList(),
                totalResolved
            });
        });
    }
}
