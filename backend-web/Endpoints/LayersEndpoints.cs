using AstroObservatory.Data;
using AstroObservatory.Models;
using AstroObservatory.Services;
using Microsoft.EntityFrameworkCore;

namespace AstroObservatory.Endpoints;

public static class LayersEndpoints
{
    public static void MapLayersEndpoints(this IEndpointRouteBuilder app)
    {
        var group = app.MapGroup("/api/captures/layers").RequireAdmin();

        group.MapPut("/", async (
            UpdateCaptureLayersRequestDto req,
            ObservatoryDbContext db,
            PythonEngineClient pyClient,
            VersionTracker versions,
            CancellationToken ct) =>
        {
            if (req.Layers is null || req.Layers.Count == 0)
                return Results.BadRequest(new { error = "Nenhuma camada informada." });

            var ids = req.Layers
                .Select(l => l.CaptureId)
                .Where(id => !string.IsNullOrWhiteSpace(id))
                .Distinct(StringComparer.Ordinal)
                .ToList();

            var records = await db.Captures
                .Where(c => ids.Contains(c.CaptureId))
                .ToDictionaryAsync(c => c.CaptureId, ct);

            int updated = 0;
            foreach (var item in req.Layers)
            {
                if (string.IsNullOrWhiteSpace(item.CaptureId) || !records.TryGetValue(item.CaptureId, out var cap))
                    continue;

                if (item.LayerOrder.HasValue)
                    cap.LayerOrder = item.LayerOrder.Value;
                if (item.Opacity.HasValue)
                    cap.Opacity = Math.Clamp(item.Opacity.Value, 0.0, 1.0);
                if (item.IsVisible.HasValue)
                    cap.IsVisible = item.IsVisible.Value;
                if (item.FeatherPct.HasValue)
                    cap.FeatherPct = Math.Clamp(item.FeatherPct.Value, 0.0, 30.0);

                updated++;
            }

            int resolvedCount = 0;
            if (req.ResolvePairKeys is not null && req.ResolvePairKeys.Count > 0)
            {
                var parsedPairs = OverlapService.ParseCanonicalPairs(req.ResolvePairKeys, null);
                resolvedCount = await OverlapService.UpsertResolvedPairsAsync(db, parsedPairs);
            }

            await db.SaveChangesAsync(ct);
            if (updated > 0)
            {
                versions.BumpCaptures();
            }

            bool reprocessing = false;
            int reprocessJobId = 0;
            ReprocessStatusDto? reprocessStatus = null;
            if (req.Reprocess && updated > 0)
            {
                var (ok, jobId, _, _, status) = await pyClient.TriggerMosaicReprocessDetailedAsync(ct);
                reprocessing = ok;
                reprocessJobId = jobId;
                reprocessStatus = status;
            }

            return Results.Ok(new
            {
                updated,
                resolvedOverlaps = resolvedCount,
                reprocessing,
                reprocessJobId,
                reprocessStatus
            });
        });
    }
}
