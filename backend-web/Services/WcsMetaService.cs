using System.Collections.Concurrent;
using System.Text.Json;
using AstroObservatory.Models;

namespace AstroObservatory.Services;

public sealed record WcsParsedMeta(
    int? ImageWidth,
    int? ImageHeight,
    double? PixelScaleArcsec,
    string? WcsProjection,
    int? SipOrder,
    double? CrpixX,
    double? CrpixY,
    double[][]? CdMatrix,
    double? SkyAreaSqDeg,
    double[]? ASip,
    double[]? BSip,
    double? SipNorm)
{
    public static readonly WcsParsedMeta Empty = new(null, null, null, null, null, null, null, null, null, null, null, null);
}

public sealed record CachedTechnicalMeta(
    long ImageTicks,
    string? ImagePath,
    long WcsTicks,
    string? WcsPath,
    DetailedImageMetadataResult ImageMeta,
    WcsParsedMeta WcsMeta);

/// <summary>
/// Technical metadata (EXIF/container header + WCS JSON) per capture, cached by file mtime.
/// To avoid several disk stat calls per capture on every list request, a validated entry is trusted
/// for <see cref="RevalidateAfterMs"/> and explicitly invalidated on webhook/delete.
/// </summary>
public sealed class WcsMetaService
{
    private const long RevalidateAfterMs = 15_000;

    private sealed record Entry(
        CachedTechnicalMeta Meta,
        string? ImageFileNameKey,
        string? WcsJsonPathKey,
        long ValidatedAtTick);

    private readonly AppPaths _paths;
    private readonly ConcurrentDictionary<string, Entry> _cache = new(StringComparer.Ordinal);

    public WcsMetaService(AppPaths paths)
    {
        _paths = paths;
    }

    public void Invalidate(string captureId) => _cache.TryRemove(captureId, out _);

    /// <summary>Returns the WCS JSON path for a capture, only if it lies inside data/solved.</summary>
    public string? ResolveWcsPath(CaptureRecord cap, out FileInfo? info)
    {
        info = null;
        var defaultInfo = new FileInfo(Path.Combine(_paths.SolvedDir, $"{cap.CaptureId}_wcs.json"));
        if (defaultInfo.Exists)
        {
            info = defaultInfo;
            return defaultInfo.FullName;
        }

        if (PathSafety.IsPathInside(_paths.SolvedDirFull, cap.WcsJsonPath, out var full))
        {
            var fi = new FileInfo(full);
            if (fi.Exists)
            {
                info = fi;
                return fi.FullName;
            }
        }
        return null;
    }

    public async Task<CachedTechnicalMeta> GetTechnicalMetaAsync(CaptureRecord cap)
    {
        long now = Environment.TickCount64;
        if (_cache.TryGetValue(cap.CaptureId, out var entry) &&
            now - entry.ValidatedAtTick < RevalidateAfterMs &&
            string.Equals(entry.ImageFileNameKey, cap.ImageFileName, StringComparison.Ordinal) &&
            string.Equals(entry.WcsJsonPathKey, cap.WcsJsonPath, StringComparison.Ordinal))
        {
            return entry.Meta;
        }

        var capDir = Path.Combine(_paths.CapturesDir, cap.CaptureId);
        var imgInfo = CaptureStorage.FindCaptureImageFile(capDir, cap.ImageFileName);
        var wcsPath = ResolveWcsPath(cap, out var wcsInfo);

        string? imgPath = imgInfo?.FullName;
        long imgTicks = imgInfo?.LastWriteTimeUtc.Ticks ?? -1L;
        long wcsTicks = wcsInfo?.LastWriteTimeUtc.Ticks ?? -1L;

        if (entry is not null &&
            entry.Meta.ImageTicks == imgTicks &&
            entry.Meta.WcsTicks == wcsTicks &&
            string.Equals(entry.Meta.ImagePath, imgPath, StringComparison.Ordinal) &&
            string.Equals(entry.Meta.WcsPath, wcsPath, StringComparison.Ordinal))
        {
            _cache[cap.CaptureId] = entry with
            {
                ValidatedAtTick = now,
                ImageFileNameKey = cap.ImageFileName,
                WcsJsonPathKey = cap.WcsJsonPath
            };
            return entry.Meta;
        }

        var imgMeta = ImageMetadataExtractor.ExtractDetailedFromFile(imgPath ?? string.Empty);
        var wcsMeta = await ParseWcsJsonAsync(wcsPath);
        var fresh = new CachedTechnicalMeta(imgTicks, imgPath, wcsTicks, wcsPath, imgMeta, wcsMeta);
        _cache[cap.CaptureId] = new Entry(fresh, cap.ImageFileName, cap.WcsJsonPath, now);
        return fresh;
    }

    public static async Task<WcsParsedMeta> ParseWcsJsonAsync(string? wcsPath)
    {
        if (string.IsNullOrWhiteSpace(wcsPath))
            return WcsParsedMeta.Empty;

        var raw = await SharedFileIO.TryReadAllTextSharedAsync(wcsPath);
        if (string.IsNullOrWhiteSpace(raw))
            return WcsParsedMeta.Empty;

        try
        {
            using var doc = JsonDocument.Parse(raw);
            var r = doc.RootElement;

            int? imgW = r.TryGetProperty("image_width", out var iwP) && iwP.TryGetInt32(out var iw) && iw > 0 ? iw : null;
            int? imgH = r.TryGetProperty("image_height", out var ihP) && ihP.TryGetInt32(out var ih) && ih > 0 ? ih : null;
            double? pxScale = r.TryGetProperty("pixel_scale_arcsec", out var psP) && psP.TryGetDouble(out var ps) && double.IsFinite(ps) && ps > 0
                ? Math.Round(ps, 4)
                : null;
            double? skyAreaSqDeg = r.TryGetProperty("sky_area_sq_deg", out var saP) && saP.TryGetDouble(out var sa) && double.IsFinite(sa) && sa > 0
                ? Math.Round(sa, 2)
                : null;

            string? explicitProj = r.TryGetProperty("projection", out var projP) && projP.ValueKind == JsonValueKind.String
                ? projP.GetString()
                : null;

            double[]? aSip = ParseDoubleArray(r, "a_sip");
            double[]? bSip = ParseDoubleArray(r, "b_sip");
            int aSipLen = aSip?.Length ?? 0;
            double? sipNorm = r.TryGetProperty("sip_norm", out var snP) && snP.TryGetDouble(out var sn) && double.IsFinite(sn) && sn > 0
                ? sn
                : null;

            string wcsProj = !string.IsNullOrWhiteSpace(explicitProj)
                ? explicitProj!
                : (aSipLen > 0 ? "TAN-SIP" : "TAN");
            int sipOrder = wcsProj.Equals("EQUIRECTANGULAR", StringComparison.OrdinalIgnoreCase)
                ? 0
                : (aSipLen >= 7 ? 3 : (aSipLen >= 3 ? 2 : 0));

            double? crpixX = r.TryGetProperty("crpix_x", out var cxP) && cxP.TryGetDouble(out var cx) && double.IsFinite(cx) ? Math.Round(cx, 3) : null;
            double? crpixY = r.TryGetProperty("crpix_y", out var cyP) && cyP.TryGetDouble(out var cy) && double.IsFinite(cy) ? Math.Round(cy, 3) : null;

            double[][]? cdMatrix = null;
            if (r.TryGetProperty("cd", out var cdP) && cdP.ValueKind == JsonValueKind.Array && cdP.GetArrayLength() == 2)
            {
                var row0 = cdP[0];
                var row1 = cdP[1];
                if (row0.ValueKind == JsonValueKind.Array && row0.GetArrayLength() == 2 &&
                    row1.ValueKind == JsonValueKind.Array && row1.GetArrayLength() == 2 &&
                    row0[0].TryGetDouble(out var c00) && row0[1].TryGetDouble(out var c01) &&
                    row1[0].TryGetDouble(out var c10) && row1[1].TryGetDouble(out var c11) &&
                    double.IsFinite(c00) && double.IsFinite(c01) && double.IsFinite(c10) && double.IsFinite(c11))
                {
                    cdMatrix = new[]
                    {
                        new[] { c00, c01 },
                        new[] { c10, c11 }
                    };
                }
            }

            return new WcsParsedMeta(imgW, imgH, pxScale, wcsProj, sipOrder, crpixX, crpixY, cdMatrix, skyAreaSqDeg, aSip, bSip, sipNorm);
        }
        catch
        {
            return WcsParsedMeta.Empty;
        }
    }

    private static double[]? ParseDoubleArray(JsonElement root, string propName)
    {
        if (!root.TryGetProperty(propName, out var arrEl) || arrEl.ValueKind != JsonValueKind.Array)
            return null;
        int len = arrEl.GetArrayLength();
        if (len == 0) return null;
        var arr = new double[len];
        int idx = 0;
        foreach (var item in arrEl.EnumerateArray())
        {
            if (!item.TryGetDouble(out var val) || !double.IsFinite(val))
                return null;
            arr[idx++] = val;
        }
        return arr;
    }
}
