using System.Globalization;
using System.Text;
using System.Xml.Linq;
using AstroObservatory.Data;
using AstroObservatory.Services;
using Microsoft.EntityFrameworkCore;

namespace AstroObservatory.Endpoints;

public static class ExportEndpoints
{
    public static void MapExportEndpoints(this IEndpointRouteBuilder app)
    {
        var group = app.MapGroup("/api/export");

        // Contract §5: GET /api/export/captures.csv (public, completed+visible, NO GPS lat/lon)
        group.MapGet("/captures.csv", async (ObservatoryDbContext db, HttpResponse response, CancellationToken ct) =>
        {
            var caps = await db.Captures
                .AsNoTracking()
                .Where(c => c.Status == "COMPLETED" && c.IsVisible)
                .OrderByDescending(c => c.CreatedUtc)
                .Select(c => new
                {
                    c.CaptureId,
                    c.CreatedUtc,
                    c.TimestampUtc,
                    c.DeviceModel,
                    c.SolveMode,
                    c.SolvedRaDeg,
                    c.SolvedDecDeg,
                    c.SolvedFovHorizontalDeg,
                    c.SolvedFovVerticalDeg,
                    c.SolvedRotationDeg,
                    c.RmsErrorArcsec,
                    c.MatchedStars,
                    c.FrameCount,
                    c.SingleExposureSec,
                    c.TotalIntegrationSec,
                    c.Iso,
                    c.LimitingMag,
                    c.SkyBrightnessMagArcsec2,
                    c.PhotometricZeroPoint,
                    c.FwhmArcsec,
                    c.Elongation,
                    c.QualityScore,
                    c.DetectedStars
                })
                .ToListAsync(ct);

            var sb = new StringBuilder(1024 + caps.Count * 160);
            sb.AppendLine(
                "captureId,createdUtc,timestampUtc,deviceModel,solveMode," +
                "solvedRaDeg,solvedDecDeg,solvedFovHorizontalDeg,solvedFovVerticalDeg,solvedRotationDeg," +
                "rmsErrorArcsec,matchedStars,frameCount,singleExposureSec,totalIntegrationSec,iso," +
                "limitingMag,skyBrightnessMagArcsec2,photometricZeroPoint,fwhmArcsec,elongation,qualityScore,detectedStars");

            foreach (var c in caps)
            {
                sb.Append(CsvEscape(c.CaptureId)).Append(',');
                sb.Append(CsvEscape(c.CreatedUtc.ToString("O", CultureInfo.InvariantCulture))).Append(',');
                sb.Append(CsvEscape(c.TimestampUtc)).Append(',');
                sb.Append(CsvEscape(c.DeviceModel)).Append(',');
                sb.Append(CsvEscape(c.SolveMode)).Append(',');
                sb.Append(FmtD(c.SolvedRaDeg)).Append(',');
                sb.Append(FmtD(c.SolvedDecDeg)).Append(',');
                sb.Append(FmtD(c.SolvedFovHorizontalDeg)).Append(',');
                sb.Append(FmtD(c.SolvedFovVerticalDeg)).Append(',');
                sb.Append(FmtD(c.SolvedRotationDeg)).Append(',');
                sb.Append(FmtD(c.RmsErrorArcsec)).Append(',');
                sb.Append(FmtI(c.MatchedStars)).Append(',');
                sb.Append(FmtI(c.FrameCount)).Append(',');
                sb.Append(FmtD(c.SingleExposureSec)).Append(',');
                sb.Append(FmtD(c.TotalIntegrationSec)).Append(',');
                sb.Append(FmtI(c.Iso)).Append(',');
                sb.Append(FmtD(c.LimitingMag)).Append(',');
                sb.Append(FmtD(c.SkyBrightnessMagArcsec2)).Append(',');
                sb.Append(FmtD(c.PhotometricZeroPoint)).Append(',');
                sb.Append(FmtD(c.FwhmArcsec)).Append(',');
                sb.Append(FmtD(c.Elongation)).Append(',');
                sb.Append(FmtD(c.QualityScore)).Append(',');
                sb.AppendLine(FmtI(c.DetectedStars));
            }

            response.Headers.ContentDisposition = "attachment; filename=\"stellarapp_captures.csv\"";
            return Results.Bytes(Encoding.UTF8.GetBytes(sb.ToString()), "text/csv; charset=utf-8");
        });

        // Contract §5: GET /api/export/captures.json (public, completed+visible, NO GPS lat/lon)
        group.MapGet("/captures.json", async (ObservatoryDbContext db, HttpResponse response, CancellationToken ct) =>
        {
            var caps = await db.Captures
                .AsNoTracking()
                .Where(c => c.Status == "COMPLETED" && c.IsVisible)
                .OrderByDescending(c => c.CreatedUtc)
                .Select(c => new
                {
                    captureId = c.CaptureId,
                    createdUtc = c.CreatedUtc,
                    timestampUtc = c.TimestampUtc,
                    deviceModel = c.DeviceModel,
                    solveMode = c.SolveMode,
                    solvedRaDeg = c.SolvedRaDeg,
                    solvedDecDeg = c.SolvedDecDeg,
                    solvedFovHorizontalDeg = c.SolvedFovHorizontalDeg,
                    solvedFovVerticalDeg = c.SolvedFovVerticalDeg,
                    solvedRotationDeg = c.SolvedRotationDeg,
                    rmsErrorArcsec = c.RmsErrorArcsec,
                    matchedStars = c.MatchedStars,
                    frameCount = c.FrameCount,
                    singleExposureSec = c.SingleExposureSec,
                    totalIntegrationSec = c.TotalIntegrationSec,
                    iso = c.Iso,
                    footprintJson = c.FootprintJson,
                    limitingMag = c.LimitingMag,
                    skyBrightnessMagArcsec2 = c.SkyBrightnessMagArcsec2,
                    photometricZeroPoint = c.PhotometricZeroPoint,
                    fwhmArcsec = c.FwhmArcsec,
                    elongation = c.Elongation,
                    qualityScore = c.QualityScore,
                    detectedStars = c.DetectedStars
                })
                .ToListAsync(ct);

            response.Headers.ContentDisposition = "attachment; filename=\"stellarapp_captures.json\"";
            return Results.Ok(caps);
        });

        // Contract §5: GET /api/export/footprints.kml (public, completed+visible, NO GPS lat/lon)
        group.MapGet("/footprints.kml", async (ObservatoryDbContext db, HttpResponse response, CancellationToken ct) =>
        {
            var caps = await db.Captures
                .AsNoTracking()
                .Where(c => c.Status == "COMPLETED" && c.IsVisible && c.FootprintJson != null)
                .OrderByDescending(c => c.CreatedUtc)
                .Select(c => new
                {
                    c.CaptureId,
                    c.TimestampUtc,
                    c.CreatedUtc,
                    c.DeviceModel,
                    c.SolvedRaDeg,
                    c.SolvedDecDeg,
                    c.TotalIntegrationSec,
                    c.FootprintJson
                })
                .ToListAsync(ct);

            XNamespace ns = "http://www.opengis.net/kml/2.2";
            var document = new XElement(ns + "Document",
                new XElement(ns + "name", "StellarApp Sky Footprints"),
                new XElement(ns + "Style",
                    new XAttribute("id", "footprintStyle"),
                    new XElement(ns + "LineStyle",
                        new XElement(ns + "color", "ff38bdf8"),
                        new XElement(ns + "width", "2")),
                    new XElement(ns + "PolyStyle",
                        new XElement(ns + "color", "3338bdf8"))));

            foreach (var c in caps)
            {
                var pts = SphericalGeometry.ParseFootprint(c.FootprintJson);
                if (pts is null || pts.Count < 3) continue;

                var coords = new StringBuilder();
                foreach (var (ra, dec) in pts)
                {
                    double lon = ra > 180.0 ? ra - 360.0 : ra;
                    coords.Append(lon.ToString("0.#####", CultureInfo.InvariantCulture))
                          .Append(',')
                          .Append(dec.ToString("0.#####", CultureInfo.InvariantCulture))
                          .Append(",0 ");
                }
                // Close polygon ring
                var first = pts[0];
                double firstLon = first.Ra > 180.0 ? first.Ra - 360.0 : first.Ra;
                coords.Append(firstLon.ToString("0.#####", CultureInfo.InvariantCulture))
                      .Append(',')
                      .Append(first.Dec.ToString("0.#####", CultureInfo.InvariantCulture))
                      .Append(",0");

                var dateLabel = !string.IsNullOrWhiteSpace(c.TimestampUtc)
                    ? c.TimestampUtc
                    : c.CreatedUtc.ToString("O", CultureInfo.InvariantCulture);
                var descParts = new List<string> { $"CaptureId: {c.CaptureId}", $"Date: {dateLabel}" };
                if (!string.IsNullOrWhiteSpace(c.DeviceModel))
                    descParts.Add($"Device: {c.DeviceModel}");
                if (c.SolvedRaDeg.HasValue && c.SolvedDecDeg.HasValue)
                    descParts.Add($"Center J2000: RA {c.SolvedRaDeg.Value.ToString("0.####", CultureInfo.InvariantCulture)}°, Dec {c.SolvedDecDeg.Value.ToString("0.####", CultureInfo.InvariantCulture)}°");
                if (c.TotalIntegrationSec is > 0)
                    descParts.Add($"Integration: {c.TotalIntegrationSec.Value.ToString("0.##", CultureInfo.InvariantCulture)}s");

                document.Add(new XElement(ns + "Placemark",
                    new XElement(ns + "name", c.CaptureId),
                    new XElement(ns + "description", string.Join(" | ", descParts)),
                    new XElement(ns + "styleUrl", "#footprintStyle"),
                    new XElement(ns + "Polygon",
                        new XElement(ns + "outerBoundaryIs",
                            new XElement(ns + "LinearRing",
                                new XElement(ns + "coordinates", coords.ToString()))))));
            }

            var kml = new XDocument(
                new XDeclaration("1.0", "utf-8", null),
                new XElement(ns + "kml", document));

            using var ms = new MemoryStream();
            kml.Save(ms);
            response.Headers.ContentDisposition = "attachment; filename=\"stellarapp_footprints.kml\"";
            return Results.Bytes(ms.ToArray(), "application/vnd.google-earth.kml+xml; charset=utf-8");
        });
    }

    private static string CsvEscape(string? raw)
    {
        if (string.IsNullOrEmpty(raw)) return string.Empty;
        bool needsQuotes = raw.IndexOfAny(new[] { ',', '"', '\r', '\n' }) >= 0;
        if (!needsQuotes) return raw;
        return "\"" + raw.Replace("\"", "\"\"", StringComparison.Ordinal) + "\"";
    }

    private static string FmtD(double? val) =>
        val.HasValue && double.IsFinite(val.Value) ? val.Value.ToString("G", CultureInfo.InvariantCulture) : string.Empty;

    private static string FmtI(int? val) =>
        val.HasValue ? val.Value.ToString(CultureInfo.InvariantCulture) : string.Empty;
}
