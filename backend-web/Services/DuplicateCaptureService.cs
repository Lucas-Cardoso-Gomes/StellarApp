using System.Collections.Concurrent;
using System.Globalization;
using System.Security.Cryptography;
using AstroObservatory.Models;

namespace AstroObservatory.Services;

public sealed class DuplicateCaptureService
{
    private sealed record CachedFileHash(
        string FilePath,
        long LastWriteTicks,
        long FileSize,
        string PartialFingerprintHex,
        string Sha256Hex);

    private readonly ConcurrentDictionary<string, CachedFileHash> _shaCache = new(StringComparer.Ordinal);

    public void RemoveFromCache(string captureId)
    {
        _shaCache.TryRemove(captureId, out _);
    }

    public DuplicateScanResultDto ScanDuplicates(
        IReadOnlyList<CaptureListItemDto> captures,
        string capturesDir,
        IReadOnlyDictionary<string, string>? pixelHashes,
        string? requestedMode)
    {
        var mode = NormalizeMode(requestedMode);

        var prepared = new List<PreparedCapture>(captures.Count);
        foreach (var cap in captures)
        {
            var capDir = Path.Combine(capturesDir, cap.CaptureId);
            var imgPath = FindScienceImagePath(capDir, cap.ImageFileName);
            var (fileSize, lastWriteTicks) = GetFileStat(imgPath);
            long diskBytes = GetCaptureDirectoryBytes(capDir, cap.FileSizeBytes ?? fileSize);

            string? pixelHash = null;
            if (mode == "pixel" &&
                pixelHashes is not null &&
                pixelHashes.TryGetValue(cap.CaptureId, out var rawPixelHash) &&
                !string.IsNullOrWhiteSpace(rawPixelHash))
            {
                pixelHash = rawPixelHash.Trim().ToLowerInvariant();
            }

            prepared.Add(new PreparedCapture(
                Dto: cap,
                ImagePath: imgPath,
                FileSize: fileSize,
                LastWriteTicks: lastWriteTicks,
                DiskBytes: diskBytes,
                PixelHash: pixelHash,
                QualityScore: ComputeQualityScore(cap, diskBytes)));
        }

        // Phase 1: Group strictly by exact file size -> partial (head+mid+tail) fingerprint -> full SHA-256
        // Avoids hashing unique-size files and avoids full-reading same-size uncompressed TIFFs unless needed.
        var shaByCaptureId = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var sizeGroup in prepared
            .Where(p => p.FileSize > 0 && !string.IsNullOrEmpty(p.ImagePath))
            .GroupBy(p => p.FileSize))
        {
            var bucket = sizeGroup.ToList();
            if (bucket.Count < 2)
                continue;

            var byPartial = new Dictionary<string, List<PreparedCapture>>(StringComparer.Ordinal);
            foreach (var item in bucket)
            {
                string? fp = ComputeOrGetPartialFingerprint(item);
                if (string.IsNullOrEmpty(fp))
                    continue;
                if (!byPartial.TryGetValue(fp, out var sub))
                {
                    sub = new List<PreparedCapture>();
                    byPartial[fp] = sub;
                }
                sub.Add(item);
            }

            foreach (var subBucket in byPartial.Values.Where(v => v.Count > 1))
            {
                foreach (var item in subBucket)
                {
                    string? fullSha = ComputeOrGetFullSha256(item);
                    if (!string.IsNullOrEmpty(fullSha))
                    {
                        shaByCaptureId[item.Dto.CaptureId] = fullSha;
                    }
                }
            }
        }

        // Build exact equivalence clusters (NO transitive chaining across dissimilar items, NO WCS sky-region grouping)
        var exactGroupsByKey = new Dictionary<string, (string Kind, List<PreparedCapture> Items)>(StringComparer.Ordinal);
        var assignedIds = new HashSet<string>(StringComparer.Ordinal);

        foreach (var item in prepared)
        {
            if (shaByCaptureId.TryGetValue(item.Dto.CaptureId, out var sha))
            {
                string key = $"sha:{sha}";
                if (!exactGroupsByKey.TryGetValue(key, out var entry))
                {
                    entry = ("EXACT_HASH", new List<PreparedCapture>());
                    exactGroupsByKey[key] = entry;
                }
                entry.Items.Add(item);
            }
        }

        var rawGroups = new List<(string Kind, List<PreparedCapture> Items)>();
        foreach (var entry in exactGroupsByKey.Values)
        {
            if (entry.Items.Count > 1)
            {
                rawGroups.Add(entry);
                foreach (var item in entry.Items)
                    assignedIds.Add(item.Dto.CaptureId);
            }
        }

        // Optional Phase 2 ("pixel" mode): exact pixel-for-pixel SHA-256 equality (catches re-saved lossless / EXIF-stripped copies)
        if (mode == "pixel")
        {
            var pixelBuckets = new Dictionary<string, List<PreparedCapture>>(StringComparer.Ordinal);
            foreach (var item in prepared)
            {
                if (string.IsNullOrEmpty(item.PixelHash))
                    continue;
                if (!pixelBuckets.TryGetValue(item.PixelHash, out var list))
                {
                    list = new List<PreparedCapture>();
                    pixelBuckets[item.PixelHash] = list;
                }
                list.Add(item);
            }

            foreach (var list in pixelBuckets.Values.Where(l => l.Count > 1))
            {
                // Skip if all members already belong to the exact same byte-for-byte SHA-256 group
                var distinctShas = list
                    .Select(x => shaByCaptureId.GetValueOrDefault(x.Dto.CaptureId))
                    .Where(s => !string.IsNullOrEmpty(s))
                    .Distinct(StringComparer.Ordinal)
                    .ToList();
                bool allAlreadyInOneShaGroup =
                    distinctShas.Count == 1 && list.All(x => shaByCaptureId.ContainsKey(x.Dto.CaptureId));
                if (allAlreadyInOneShaGroup)
                    continue;

                // Include only items not already emitted in a separate SHA group (or merge cleanly without cross-mixing)
                var remaining = list.Where(x => !assignedIds.Contains(x.Dto.CaptureId)).ToList();
                if (remaining.Count > 1)
                {
                    rawGroups.Add(("EXACT_PIXEL_HASH", remaining));
                    foreach (var item in remaining)
                        assignedIds.Add(item.Dto.CaptureId);
                }
            }
        }

        var groups = new List<DuplicateGroupDto>(rawGroups.Count);
        int groupSeq = 1;

        foreach (var (kind, members) in rawGroups)
        {
            var ordered = members
                .OrderByDescending(m => m.QualityScore)
                .ThenBy(m => m.Dto.CreatedUtc)
                .ThenBy(m => m.Dto.CaptureId, StringComparer.Ordinal)
                .ToList();

            var keepItem = ordered[0];
            string? keepSha = shaByCaptureId.GetValueOrDefault(keepItem.Dto.CaptureId);
            long groupReclaimable = 0;

            bool isExactFile = kind == "EXACT_HASH";
            string badgeLabel = isExactFile ? "Arquivo 100% Idêntico" : "Pixels 100% Idênticos";
            string dupReason = isExactFile
                ? "Mesmo arquivo exato bit a bit (SHA-256 idêntico)"
                : "Mesmos pixels exatos bit a bit (100% idêntica no conteúdo da imagem)";

            var memberDtos = new List<DuplicateMemberDto>(ordered.Count);
            for (int rank = 0; rank < ordered.Count; rank++)
            {
                var cur = ordered[rank];
                bool isKeep = rank == 0;
                if (!isKeep)
                    groupReclaimable += cur.DiskBytes;

                string? curSha = shaByCaptureId.GetValueOrDefault(cur.Dto.CaptureId);
                bool sameSha = !isKeep && !string.IsNullOrEmpty(curSha) && string.Equals(curSha, keepSha, StringComparison.Ordinal);

                memberDtos.Add(new DuplicateMemberDto
                {
                    Capture = cur.Dto,
                    RecommendedAction = isKeep ? "KEEP" : "DELETE",
                    QualityScore = Math.Round(cur.QualityScore, 1),
                    RecommendationReason = isKeep ? BuildKeepReason(cur) : dupReason,
                    MatchKind = isKeep ? "REFERENCE" : kind,
                    MatchBadge = isKeep ? "Manter ★" : badgeLabel,
                    SimilarityPct = 100.0,
                    VisualSimilarityPct = 100.0,
                    SkyOverlapPct = null,
                    CenterSepDeg = null,
                    ExactSha256Match = sameSha || isExactFile,
                    DiskSizeBytes = cur.DiskBytes,
                    Sha256Short = curSha is { Length: >= 12 }
                        ? curSha[..12]
                        : (cur.PixelHash is { Length: >= 12 } ? $"px:{cur.PixelHash[..10]}" : null)
                });
            }

            groups.Add(new DuplicateGroupDto
            {
                GroupId = groupSeq++,
                PrimaryKind = kind,
                PrimaryBadge = badgeLabel,
                MaxSimilarityPct = 100.0,
                RecommendedKeepId = keepItem.Dto.CaptureId,
                ReclaimableBytes = groupReclaimable,
                Members = memberDtos
            });
        }

        var sortedGroups = groups
            .OrderByDescending(g => g.PrimaryKind == "EXACT_HASH")
            .ThenByDescending(g => g.ReclaimableBytes)
            .ThenByDescending(g => g.Members.Count)
            .ToList();

        for (int i = 0; i < sortedGroups.Count; i++)
        {
            sortedGroups[i].GroupId = i + 1;
        }

        return new DuplicateScanResultDto
        {
            Mode = mode,
            PerceptualEngineActive = mode == "pixel" && pixelHashes is { Count: > 0 },
            TotalCapturesScanned = captures.Count,
            DuplicateGroupCount = sortedGroups.Count,
            RemovableCapturesCount = sortedGroups.Sum(g => Math.Max(0, g.Members.Count - 1)),
            ReclaimableBytes = sortedGroups.Sum(g => g.ReclaimableBytes),
            Groups = sortedGroups
        };
    }

    private sealed record PreparedCapture(
        CaptureListItemDto Dto,
        string? ImagePath,
        long FileSize,
        long LastWriteTicks,
        long DiskBytes,
        string? PixelHash,
        double QualityScore);

    private static string NormalizeMode(string? raw)
    {
        var m = (raw ?? string.Empty).Trim().ToLowerInvariant();
        return m == "pixel" ? "pixel" : "exact";
    }

    private static (long FileSize, long LastWriteTicks) GetFileStat(string? filePath)
    {
        if (string.IsNullOrWhiteSpace(filePath) || !File.Exists(filePath))
            return (0L, 0L);
        try
        {
            var fi = new FileInfo(filePath);
            return (fi.Length, fi.LastWriteTimeUtc.Ticks);
        }
        catch
        {
            return (0L, 0L);
        }
    }

    private string? ComputeOrGetPartialFingerprint(PreparedCapture item)
    {
        if (string.IsNullOrWhiteSpace(item.ImagePath) || item.FileSize <= 0)
            return null;

        if (_shaCache.TryGetValue(item.Dto.CaptureId, out var cached) &&
            cached.LastWriteTicks == item.LastWriteTicks &&
            cached.FileSize == item.FileSize &&
            string.Equals(cached.FilePath, item.ImagePath, StringComparison.Ordinal))
        {
            return cached.PartialFingerprintHex;
        }

        return ComputePartialFingerprint(item.ImagePath, item.FileSize);
    }

    private string? ComputeOrGetFullSha256(PreparedCapture item)
    {
        if (string.IsNullOrWhiteSpace(item.ImagePath) || item.FileSize <= 0)
            return null;

        if (_shaCache.TryGetValue(item.Dto.CaptureId, out var cached) &&
            cached.LastWriteTicks == item.LastWriteTicks &&
            cached.FileSize == item.FileSize &&
            string.Equals(cached.FilePath, item.ImagePath, StringComparison.Ordinal) &&
            !string.IsNullOrEmpty(cached.Sha256Hex))
        {
            return cached.Sha256Hex;
        }

        try
        {
            using var fs = new FileStream(
                item.ImagePath,
                FileMode.Open,
                FileAccess.Read,
                FileShare.ReadWrite | FileShare.Delete,
                bufferSize: 131072);
            var digest = SHA256.HashData(fs);
            var fullHex = Convert.ToHexString(digest).ToLowerInvariant();
            string partialHex = ComputePartialFingerprint(item.ImagePath, item.FileSize) ?? fullHex;
            _shaCache[item.Dto.CaptureId] = new CachedFileHash(
                item.ImagePath,
                item.LastWriteTicks,
                item.FileSize,
                partialHex,
                fullHex);
            return fullHex;
        }
        catch
        {
            return null;
        }
    }

    private static string? ComputePartialFingerprint(string filePath, long fileSize)
    {
        try
        {
            const int sampleSize = 65536;
            using var fs = new FileStream(
                filePath,
                FileMode.Open,
                FileAccess.Read,
                FileShare.ReadWrite | FileShare.Delete,
                bufferSize: sampleSize);

            using var sha = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
            Span<byte> lenBytes = stackalloc byte[8];
            BitConverter.TryWriteBytes(lenBytes, fileSize);
            sha.AppendData(lenBytes);

            var buffer = new byte[sampleSize];
            if (fileSize <= sampleSize * 3L)
            {
                int read;
                while ((read = fs.Read(buffer, 0, buffer.Length)) > 0)
                {
                    sha.AppendData(buffer, 0, read);
                }
            }
            else
            {
                long[] offsets =
                [
                    0L,
                    (fileSize - sampleSize) / 2L,
                    fileSize - sampleSize
                ];
                foreach (long off in offsets)
                {
                    fs.Position = off;
                    int read = fs.Read(buffer, 0, sampleSize);
                    if (read > 0)
                    {
                        sha.AppendData(buffer, 0, read);
                    }
                }
            }

            return Convert.ToHexString(sha.GetHashAndReset()).ToLowerInvariant();
        }
        catch
        {
            return null;
        }
    }

    private static double ComputeQualityScore(CaptureListItemDto cap, long diskBytes)
    {
        double score = 0.0;

        score += cap.Status switch
        {
            "COMPLETED" => 1000.0,
            "PENDING" or "SOLVING_WCS" or "BLENDING_MOSAIC" or "GENERATING_TILES" => 400.0,
            _ => 0.0
        };

        if (cap.IsVisible) score += 40.0;

        int bits = cap.BitsPerSample ?? 8;
        if (bits >= 32) score += 260.0;
        else if (bits >= 16) score += 220.0;

        var fmt = (cap.FileFormat ?? Path.GetExtension(cap.ImageFileName)).ToUpperInvariant();
        if (fmt.Contains("TIFF") || fmt.Contains("TIF")) score += 160.0;
        else if (fmt.Contains("PNG")) score += 90.0;
        else if (fmt.Contains("WEBP")) score += 45.0;

        if (cap.MatchedStars is > 0)
        {
            score += Math.Min(150.0, cap.MatchedStars.Value * 1.8);
        }
        if (cap.RmsErrorArcsec is > 0 && double.IsFinite(cap.RmsErrorArcsec.Value))
        {
            score += Math.Max(0.0, 80.0 - Math.Min(80.0, cap.RmsErrorArcsec.Value * 6.0));
        }

        if (cap.TotalIntegrationSec is > 0 && double.IsFinite(cap.TotalIntegrationSec.Value))
        {
            score += Math.Min(180.0, Math.Log10(1.0 + cap.TotalIntegrationSec.Value) * 65.0);
        }
        if (cap.HasTelemetry) score += 55.0;

        if (cap.Megapixels is > 0)
        {
            score += Math.Min(80.0, cap.Megapixels.Value * 3.0);
        }
        if (diskBytes > 0)
        {
            score += Math.Min(35.0, Math.Log10(1.0 + diskBytes / 1024.0) * 6.0);
        }

        return score;
    }

    private static string BuildKeepReason(PreparedCapture item)
    {
        var cap = item.Dto;
        var reasons = new List<string>();

        if (cap.Status == "COMPLETED") reasons.Add("Astrometria resolvida");
        if ((cap.BitsPerSample ?? 0) >= 16 || (cap.FileFormat ?? "").Contains("TIFF", StringComparison.OrdinalIgnoreCase))
        {
            var bitsLabel = cap.BitsPerSample is >= 16 ? $" {cap.BitsPerSample}-bit" : "";
            reasons.Add($"{(cap.FileFormat ?? "TIFF")}{bitsLabel}");
        }
        if (cap.TotalIntegrationSec is > 0)
        {
            reasons.Add($"Exp {Math.Round(cap.TotalIntegrationSec.Value, 1).ToString(CultureInfo.InvariantCulture)}s");
        }
        if (cap.MatchedStars is > 0)
        {
            var rmsPart = cap.RmsErrorArcsec is > 0
                ? $", RMS {cap.RmsErrorArcsec.Value.ToString("0.00", CultureInfo.InvariantCulture)}\""
                : "";
            reasons.Add($"{cap.MatchedStars}★{rmsPart}");
        }
        if (reasons.Count == 0)
        {
            reasons.Add("Captura original mais completa");
        }

        return "Melhor versão: " + string.Join(" • ", reasons);
    }

    private static string? FindScienceImagePath(string capDir, string? imageFileName)
    {
        if (!string.IsNullOrWhiteSpace(imageFileName))
        {
            var direct = Path.Combine(capDir, Path.GetFileName(imageFileName));
            if (File.Exists(direct)) return direct;
        }
        if (!Directory.Exists(capDir)) return null;
        foreach (var p in Directory.EnumerateFiles(capDir).OrderBy(x => x, StringComparer.OrdinalIgnoreCase))
        {
            var name = Path.GetFileName(p);
            if (name.Equals("preview_stretched.jpg", StringComparison.OrdinalIgnoreCase)) continue;
            var ext = Path.GetExtension(name);
            if (ext.Equals(".tiff", StringComparison.OrdinalIgnoreCase) ||
                ext.Equals(".tif", StringComparison.OrdinalIgnoreCase) ||
                ext.Equals(".png", StringComparison.OrdinalIgnoreCase) ||
                ext.Equals(".jpg", StringComparison.OrdinalIgnoreCase) ||
                ext.Equals(".jpeg", StringComparison.OrdinalIgnoreCase) ||
                ext.Equals(".webp", StringComparison.OrdinalIgnoreCase))
            {
                return p;
            }
        }
        return null;
    }

    private static long GetCaptureDirectoryBytes(string capDir, long? fallbackFileBytes)
    {
        try
        {
            if (Directory.Exists(capDir))
            {
                long total = 0;
                foreach (var f in Directory.EnumerateFiles(capDir))
                {
                    total += new FileInfo(f).Length;
                }
                if (total > 0) return total;
            }
        }
        catch
        {
            // Fallback below
        }
        return fallbackFileBytes ?? 0L;
    }
}
