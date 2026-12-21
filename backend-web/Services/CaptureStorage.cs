using System.Text.Json;
using AstroObservatory.Data;
using AstroObservatory.Models;
using Microsoft.EntityFrameworkCore;

namespace AstroObservatory.Services;

/// <summary>
/// On-disk capture storage: upload validation, saving new captures (with cleanup on failure),
/// locating science images and deleting capture artifacts.
/// </summary>
public sealed class CaptureStorage
{
    public const string PreviewFileName = "preview_stretched.jpg";
    public const string TelemetryFileName = "telemetry.json";
    public const long MaxTelemetryBytes = 1L * 1024 * 1024;

    public static readonly IReadOnlySet<string> ImageExtensions =
        new HashSet<string>(StringComparer.OrdinalIgnoreCase) { ".tif", ".tiff", ".png", ".jpg", ".jpeg", ".webp" };

    private readonly AppPaths _paths;
    private readonly WcsMetaService _wcsMeta;
    private readonly DuplicateCaptureService _dupService;
    private readonly VersionTracker _versions;
    private readonly ILogger<CaptureStorage> _logger;
    private readonly SemaphoreSlim _insertLock = new(1, 1);

    public CaptureStorage(
        AppPaths paths,
        WcsMetaService wcsMeta,
        DuplicateCaptureService dupService,
        VersionTracker versions,
        ILogger<CaptureStorage> logger)
    {
        _paths = paths;
        _wcsMeta = wcsMeta;
        _dupService = dupService;
        _versions = versions;
        _logger = logger;
    }

    // ---------------------------------------------------------------- validation helpers

    public static bool HasAllowedImageExtension(string? fileName) =>
        !string.IsNullOrWhiteSpace(fileName) && ImageExtensions.Contains(Path.GetExtension(fileName));

    public static bool HasJsonExtension(string? fileName) =>
        !string.IsNullOrWhiteSpace(fileName) &&
        Path.GetExtension(fileName).Equals(".json", StringComparison.OrdinalIgnoreCase);

    /// <summary>Every uploaded part must be an allowlisted image (.tif/.tiff/.png/.jpg/.jpeg/.webp) or a .json telemetry file.</summary>
    public static string? ValidateUploadedFiles(IFormFileCollection files)
    {
        foreach (var f in files)
        {
            var raw = !string.IsNullOrWhiteSpace(f.FileName) ? f.FileName : f.Name;
            var fileName = Path.GetFileName(raw ?? string.Empty);
            if (HasAllowedImageExtension(fileName)) continue;
            if (HasJsonExtension(fileName))
            {
                if (f.Length > MaxTelemetryBytes)
                    return $"Arquivo de telemetria muito grande: {fileName}.";
                continue;
            }
            return $"Tipo de arquivo não permitido: '{fileName}'. Use .tif, .tiff, .png, .jpg, .jpeg, .webp ou .json.";
        }
        return null;
    }

    /// <summary>Candidate science image inside a multipart batch (excludes the preview/telemetry parts).</summary>
    public static bool IsSupportedImageFile(IFormFile file)
    {
        if (file.Length == 0) return false;
        if (string.Equals(file.Name, PreviewFileName, StringComparison.OrdinalIgnoreCase) ||
            string.Equals(file.Name, TelemetryFileName, StringComparison.OrdinalIgnoreCase))
            return false;
        return HasAllowedImageExtension(file.FileName);
    }

    /// <summary>Checks the magic bytes of an uploaded image (TIFF/BigTIFF, PNG, JPEG, WebP).</summary>
    public static async Task<bool> HasImageSignatureAsync(IFormFile file, CancellationToken ct = default)
    {
        try
        {
            var buf = new byte[12];
            await using var s = file.OpenReadStream();
            int read = 0;
            while (read < buf.Length)
            {
                int n = await s.ReadAsync(buf.AsMemory(read, buf.Length - read), ct);
                if (n == 0) break;
                read += n;
            }
            if (read < 4) return false;

            bool tiff = (buf[0] == (byte)'I' && buf[1] == (byte)'I' && (buf[2] == 0x2A || buf[2] == 0x2B) && buf[3] == 0x00) ||
                        (buf[0] == (byte)'M' && buf[1] == (byte)'M' && buf[2] == 0x00 && (buf[3] == 0x2A || buf[3] == 0x2B));
            bool jpeg = buf[0] == 0xFF && buf[1] == 0xD8;
            bool png = read >= 8 && buf[0] == 0x89 && buf[1] == 0x50 && buf[2] == 0x4E && buf[3] == 0x47 &&
                       buf[4] == 0x0D && buf[5] == 0x0A && buf[6] == 0x1A && buf[7] == 0x0A;
            bool webp = read >= 12 && buf[0] == (byte)'R' && buf[1] == (byte)'I' && buf[2] == (byte)'F' && buf[3] == (byte)'F' &&
                        buf[8] == (byte)'W' && buf[9] == (byte)'E' && buf[10] == (byte)'B' && buf[11] == (byte)'P';
            return tiff || jpeg || png || webp;
        }
        catch
        {
            return false;
        }
    }

    public static string SanitizeImageFileName(IFormFile file)
    {
        if (string.Equals(file.Name, "stacked_linear.tiff", StringComparison.OrdinalIgnoreCase) ||
            string.Equals(Path.GetFileName(file.FileName), "stacked_linear.tiff", StringComparison.OrdinalIgnoreCase))
        {
            return "stacked_linear.tiff";
        }

        var rawName = Path.GetFileName(file.FileName ?? string.Empty).Trim();
        var invalid = Path.GetInvalidFileNameChars();
        var cleaned = new string(rawName.Select(ch => invalid.Contains(ch) ? '_' : ch).ToArray());
        var ext = Path.GetExtension(cleaned).ToLowerInvariant();
        if (string.IsNullOrWhiteSpace(ext) || !ImageExtensions.Contains(ext)) ext = ".tiff";

        var stem = Path.GetFileNameWithoutExtension(cleaned);
        if (string.IsNullOrWhiteSpace(stem) ||
            cleaned.Equals(PreviewFileName, StringComparison.OrdinalIgnoreCase) ||
            cleaned.Equals(TelemetryFileName, StringComparison.OrdinalIgnoreCase))
        {
            return $"input{ext}";
        }

        return $"{stem}{ext}";
    }

    // ---------------------------------------------------------------- image lookup

    public static FileInfo? FindCaptureImageFile(string capDir, string? imageFileName)
    {
        if (!string.IsNullOrWhiteSpace(imageFileName))
        {
            var direct = new FileInfo(Path.Combine(capDir, imageFileName));
            if (direct.Exists) return direct;
        }
        if (!Directory.Exists(capDir)) return null;
        foreach (var path in Directory.EnumerateFiles(capDir).OrderBy(p => p, StringComparer.OrdinalIgnoreCase))
        {
            var name = Path.GetFileName(path);
            if (name.Equals(PreviewFileName, StringComparison.OrdinalIgnoreCase)) continue;
            if (HasAllowedImageExtension(name)) return new FileInfo(path);
        }
        return null;
    }

    public static string? FindCaptureImagePath(string capDir, string? imageFileName) =>
        FindCaptureImageFile(capDir, imageFileName)?.FullName;

    // ---------------------------------------------------------------- metadata helpers

    public static void PopulateTelemetryFields(CaptureRecord record, string telemetryRawJson)
    {
        using var doc = JsonDocument.Parse(telemetryRawJson);
        var root = doc.RootElement;
        if (root.ValueKind != JsonValueKind.Object)
            throw new JsonException("telemetry.json must be a JSON object.");

        static double? Num(JsonElement obj, string name) =>
            obj.TryGetProperty(name, out var p) && p.ValueKind == JsonValueKind.Number && p.TryGetDouble(out var v) && double.IsFinite(v)
                ? v
                : null;

        if (root.TryGetProperty("capture_id", out var cidProp) && cidProp.ValueKind == JsonValueKind.String &&
            !string.IsNullOrWhiteSpace(cidProp.GetString()))
        {
            var candidateId = cidProp.GetString()!.Trim();
            if (PathSafety.IsSafeCaptureId(candidateId))
            {
                record.CaptureId = candidateId;
            }
        }
        if (root.TryGetProperty("timestamp_utc", out var tsProp) && tsProp.ValueKind == JsonValueKind.String)
        {
            var ts = tsProp.GetString();
            record.TimestampUtc = ts is { Length: > 64 } ? ts[..64] : ts;
        }
        if (root.TryGetProperty("device", out var devProp) && devProp.ValueKind == JsonValueKind.Object)
        {
            var mfg = devProp.TryGetProperty("manufacturer", out var m) && m.ValueKind == JsonValueKind.String ? m.GetString() : "";
            var mdl = devProp.TryGetProperty("model", out var md) && md.ValueKind == JsonValueKind.String ? md.GetString() : "";
            var model = $"{mfg} {mdl}".Trim();
            record.DeviceModel = model.Length > 128 ? model[..128] : model;
        }
        if (root.TryGetProperty("location", out var locProp) && locProp.ValueKind == JsonValueKind.Object)
        {
            record.Latitude = Num(locProp, "latitude") ?? record.Latitude;
            record.Longitude = Num(locProp, "longitude") ?? record.Longitude;
            record.AltitudeM = Num(locProp, "altitude_m") ?? record.AltitudeM;
        }
        if (root.TryGetProperty("pointing", out var ptProp) && ptProp.ValueKind == JsonValueKind.Object)
        {
            record.AzimuthTrueDeg = Num(ptProp, "azimuth_true_deg") ?? record.AzimuthTrueDeg;
            record.AltitudeDeg = Num(ptProp, "altitude_deg") ?? record.AltitudeDeg;
            record.RollDeg = Num(ptProp, "roll_deg") ?? record.RollDeg;
        }
        if (root.TryGetProperty("optics", out var optProp) && optProp.ValueKind == JsonValueKind.Object)
        {
            record.FovHorizontalDeg = Num(optProp, "fov_horizontal_deg") ?? record.FovHorizontalDeg;
            record.FovVerticalDeg = Num(optProp, "fov_vertical_deg") ?? record.FovVerticalDeg;
        }
        if (root.TryGetProperty("stack_info", out var stProp) && stProp.ValueKind == JsonValueKind.Object)
        {
            if (stProp.TryGetProperty("frame_count", out var fc) && fc.ValueKind == JsonValueKind.Number && fc.TryGetInt32(out var fcVal) && fcVal > 0)
                record.FrameCount = fcVal;
            if (Num(stProp, "single_exposure_sec") is { } seVal && seVal > 0)
                record.SingleExposureSec = seVal;
            if (Num(stProp, "total_integration_sec") is { } tiVal && tiVal > 0)
                record.TotalIntegrationSec = tiVal;
            else if (record.FrameCount is > 0 && record.SingleExposureSec is > 0)
                record.TotalIntegrationSec = record.FrameCount.Value * record.SingleExposureSec.Value;

            if (record.TotalIntegrationSec is > 0)
                record.ExposureSource = "TELEMETRY";

            if (stProp.TryGetProperty("iso", out var iso) && iso.ValueKind == JsonValueKind.Number && iso.TryGetInt32(out var isoVal) && isoVal > 0)
                record.Iso = isoVal;
        }
    }

    public static void ApplyImageMetadataToRecord(CaptureRecord record, string? imagePath, bool overwriteMissingExposure)
    {
        var meta = !string.IsNullOrWhiteSpace(imagePath)
            ? ImageMetadataExtractor.ExtractFromFile(imagePath)
            : new ImageMetadataResult(null, null, null, null);

        if (meta.ExposureSec.HasValue && meta.ExposureSec.Value > 0)
        {
            record.SingleExposureSec = meta.ExposureSec.Value;
            record.TotalIntegrationSec = record.FrameCount is > 0
                ? Math.Round(meta.ExposureSec.Value * record.FrameCount.Value, 6)
                : meta.ExposureSec.Value;
            record.ExposureSource = meta.ExposureSource ?? "EXIF";
        }
        else if (overwriteMissingExposure)
        {
            record.SingleExposureSec = null;
            record.TotalIntegrationSec = null;
            record.ExposureSource = "NONE";
        }

        if (!record.Iso.HasValue && meta.Iso.HasValue && meta.Iso.Value > 0)
            record.Iso = meta.Iso.Value;

        if (string.IsNullOrWhiteSpace(record.DeviceModel) && !string.IsNullOrWhiteSpace(meta.DeviceModel))
            record.DeviceModel = meta.DeviceModel;
    }

    public static async Task<string?> ReadTelemetryAsync(IFormFile? telemetryFile, CancellationToken ct = default)
    {
        if (telemetryFile is null || telemetryFile.Length == 0) return null;
        if (telemetryFile.Length > MaxTelemetryBytes)
            throw new InvalidDataException("telemetry.json excede o limite de 1 MB.");
        using var sr = new StreamReader(telemetryFile.OpenReadStream());
        return await sr.ReadToEndAsync(ct);
    }

    // ---------------------------------------------------------------- save / delete

    /// <summary>
    /// Persists one capture (image + optional preview + telemetry) and queues it to the Python engine.
    /// If anything fails before the DB row is committed, the partially written capture directory is removed.
    /// </summary>
    public async Task<(CaptureRecord Record, bool Queued)> SaveSingleCaptureAsync(
        IFormFile imageFile,
        IFormFile? previewFile,
        string? telemetryRaw,
        ObservatoryDbContext db,
        PythonEngineClient pyClient,
        CancellationToken ct = default)
    {
        if (!HasAllowedImageExtension(imageFile.FileName) && !string.Equals(imageFile.Name, "stacked_linear.tiff", StringComparison.OrdinalIgnoreCase))
            throw new InvalidDataException("Extensão de imagem não permitida.");
        if (!await HasImageSignatureAsync(imageFile, ct))
            throw new InvalidDataException("O arquivo enviado não é uma imagem TIFF/PNG/JPEG/WebP válida.");
        if (previewFile is not null && previewFile.Length > 0 && !await HasImageSignatureAsync(previewFile, ct))
            throw new InvalidDataException("A pré-visualização enviada não é uma imagem válida.");

        var record = new CaptureRecord
        {
            CaptureId = Guid.NewGuid().ToString(),
            CreatedUtc = DateTime.UtcNow,
            Status = "PENDING",
            HasTelemetry = !string.IsNullOrWhiteSpace(telemetryRaw),
            TelemetryJson = telemetryRaw,
            IsBlindSolve = string.IsNullOrWhiteSpace(telemetryRaw),
            TotalIntegrationSec = null,
            ExposureSource = null,
            Opacity = 1.0,
            IsVisible = true,
            FeatherPct = 8.0
        };

        if (!string.IsNullOrWhiteSpace(telemetryRaw))
        {
            PopulateTelemetryFields(record, telemetryRaw);
        }

        // Ensure safe, unique folder even if client resends same or malformed capture_id
        if (!PathSafety.IsSafeCaptureId(record.CaptureId) ||
            await db.Captures.AnyAsync(c => c.CaptureId == record.CaptureId, ct) ||
            Directory.Exists(Path.Combine(_paths.CapturesDir, record.CaptureId)))
        {
            record.CaptureId = Guid.NewGuid().ToString();
        }

        if (!PathSafety.TryResolveChildPath(_paths.CapturesDirFull, record.CaptureId, out var capDir))
        {
            throw new InvalidOperationException("Invalid capture directory identifier.");
        }

        bool committed = false;
        try
        {
            Directory.CreateDirectory(capDir);

            var savedImageName = SanitizeImageFileName(imageFile);
            record.ImageFileName = savedImageName;

            var imgDestPath = Path.Combine(capDir, savedImageName);
            await using (var fs = File.Create(imgDestPath))
            {
                await imageFile.CopyToAsync(fs, ct);
            }

            if (!record.TotalIntegrationSec.HasValue || record.TotalIntegrationSec.Value <= 0)
            {
                ApplyImageMetadataToRecord(record, imgDestPath, overwriteMissingExposure: true);
            }

            if (previewFile is not null && previewFile.Length > 0)
            {
                record.PreviewFileName = PreviewFileName;
                await using var fsPrev = File.Create(Path.Combine(capDir, PreviewFileName));
                await previewFile.CopyToAsync(fsPrev, ct);
            }

            if (!string.IsNullOrWhiteSpace(telemetryRaw))
            {
                await File.WriteAllTextAsync(Path.Combine(capDir, TelemetryFileName), telemetryRaw, ct);
            }

            await _insertLock.WaitAsync(ct);
            try
            {
                record.LayerOrder = (await db.Captures.MaxAsync(c => (int?)c.LayerOrder, ct) ?? 0) + 1;
                db.Captures.Add(record);
                await db.SaveChangesAsync(ct);
                committed = true;
            }
            finally
            {
                _insertLock.Release();
            }
        }
        catch
        {
            if (!committed)
            {
                db.ChangeTracker.Clear();
                await SharedFileIO.SafeDeleteDirectoryAsync(capDir);
            }
            throw;
        }

        _versions.BumpCaptures();

        var queued = await pyClient.EnqueueCaptureAsync(record.CaptureId, ct);
        if (!queued)
        {
            record.ErrorMessage = $"Aguardando motor científico Python ({pyClient.BaseUrl}).";
            await db.SaveChangesAsync(ct);
        }

        return (record, queued);
    }

    public async Task DeleteCaptureArtifactsAsync(IEnumerable<string> captureIds)
    {
        var idList = captureIds.Distinct(StringComparer.Ordinal).ToList();
        if (idList.Count == 0) return;

        await Parallel.ForEachAsync(
            idList,
            new ParallelOptions { MaxDegreeOfParallelism = 8 },
            async (id, _) =>
            {
                if (PathSafety.TryResolveChildPath(_paths.CapturesDirFull, id, out var dir))
                {
                    await SharedFileIO.SafeDeleteDirectoryAsync(dir);
                }

                if (PathSafety.TryResolveChildPath(_paths.SolvedDirFull, $"{id}_wcs.json", out var wcsFile))
                {
                    try
                    {
                        if (File.Exists(wcsFile)) File.Delete(wcsFile);
                    }
                    catch (Exception ex)
                    {
                        _logger.LogDebug(ex, "Could not delete WCS file {File}", wcsFile);
                    }
                }

                _wcsMeta.Invalidate(id);
                _dupService.RemoveFromCache(id);
            });
    }
}
