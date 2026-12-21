using AstroObservatory.Services;

namespace AstroObservatory.Endpoints;

public static class CatalogEndpoints
{
    public static void MapCatalogEndpoints(this IEndpointRouteBuilder app)
    {
        var group = app.MapGroup("/api/catalog");

        // Contract §5: GET /api/catalog/stars?magLimit=5.5 (public, Cache-Control: public, max-age=86400)
        group.MapGet("/stars", (double? magLimit, HttpResponse response, CatalogService catalogs) =>
        {
            var (exists, stars) = catalogs.GetStars(magLimit ?? 5.5);
            response.Headers.CacheControl = exists
                ? "public, max-age=86400"
                : "no-cache";
            return Results.Ok(stars);
        });

        // Contract §5: GET /api/catalog/deepsky (public, cacheable)
        group.MapGet("/deepsky", (HttpResponse response, CatalogService catalogs) =>
        {
            var snap = catalogs.GetDeepSkySnapshot();
            response.Headers.CacheControl = snap.FileTicks > 0
                ? "public, max-age=3600"
                : "no-cache";
            return Results.Bytes(snap.RawJsonBytes, "application/json; charset=utf-8");
        });
    }
}
