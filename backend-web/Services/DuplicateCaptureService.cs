using System.Collections.Concurrent;
using System.Globalization;
using System.Numerics;
using System.Security.Cryptography;
using System.Text.Json;
using System.Text.RegularExpressions;
using AstroObservatory.Models;

namespace AstroObservatory.Services;

public sealed class DuplicateCaptureService
{
    private sealed record CachedFileHash(string FilePath, long LastWriteTicks, long FileSize, string Sha256Hex);

    private readonly ConcurrentDictionary<string, CachedFileHash> _shaCache = new(StringComparer.Ordinal);

    private static readonly Regex CopySuffixRegex = new(
        @"(?:\s*\(\d+\)|\s*-\s*(?:copy|c[oó]pia)(?:\s*\(\d+\))?|(?:_|-|\s+)copy\d*)$",
        RegexOptions.IgnoreCase | RegexOptions.Compiled);

    public void RemoveFromCache(string captureId)
    {
        _shaCache.TryRemove(captureId, out _);
    }

    public DuplicateScanResultDto ScanDuplicates(
        IReadOnlyList<CaptureListItemDto> captures,
        string capturesDir,
        IReadOnlyDictionary<string, string>? perceptualHashes,
        string? requestedMode)
    {
        var mode = NormalizeMode(requestedMode);
        int maxHammingBits = mode switch
        {
            "strict" => 6,    // >= 95.3% visual similarity
            "broad" => 24,    // >= 81.2% visual similarity
            _ => 15           // >= 88.3% visual similarity
        };

        double minSkyOverlapPct = mode switch
        {
            "strict" => 95.0,
            "broad" => 74.0,
            _ => 88.0
        };

        double maxCenterSepDeg = mode switch
        {
            "strict" => 0.30,
            "broad" => 2.50,
            _ => 0.90
        };

        double maxFovDiffPct = mode switch
        {
            "strict" => 4.5,
            "broad" => 15.0,
            _ => 8.0
        };

        var items = new List<PreparedCapture>(captures.Count);
        foreach (var cap in captures)
        {
            var capDir = Path.Combine(capturesDir, cap.CaptureId);
            var imgPath = FindScienceImagePath(capDir, cap.ImageFileName);
            string? sha256 = ComputeCachedSha256(cap.CaptureId, imgPath);
            long diskBytes = GetCaptureDirectoryBytes(capDir, cap.FileSizeBytes);

            ulong pHi = 0, pLo = 0;
            bool hasPHash = false;
            if (perceptualHashes is not null &&
                perceptualHashes.TryGetValue(cap.CaptureId, out var hex) &&
                TryParseHex128(hex, out pHi, out pLo))
            {
                hasPHash = true;
            }

            items.Add(new PreparedCapture(
                Dto: cap,
                Sha256: sha256,
                HasPHash: hasPHash,
                PHashHi: pHi,
                PHashLo: pLo,
                NormalizedStem: NormalizeFileNameStem(cap.ImageFileName),
                DiskBytes: diskBytes,
                QualityScore: ComputeQualityScore(cap, diskBytes)));
        }

        int n = items.Count;
        var parent = Enumerable.Range(0, n).ToArray();
        int Find(int x)
        {
            while (parent[x] != x)
            {
                parent[x] = parent[parent[x]];
                x = parent[x];
            }
            return x;
        }
        void Union(int a, int b)
        {
            int ra = Find(a), rb = Find(b);
            if (ra != rb) parent[rb] = ra;
        }

        var pairMatches = new Dictionary<(int, int), PairMatchInfo>();

        for (int i = 0; i < n; i++)
        {
            for (int j = i + 1; j < n; j++)
            {
                var match = EvaluatePair(
                    items[i],
                    items[j],
                    mode,
                    maxHammingBits,
                    minSkyOverlapPct,
                    maxCenterSepDeg,
                    maxFovDiffPct);

                if (match is not null)
                {
                    Union(i, j);
                    pairMatches[(i, j)] = match;
                    pairMatches[(j, i)] = match;
                }
            }
        }

        var clusters = new Dictionary<int, List<int>>();
        for (int i = 0; i < n; i++)
        {
            int root = Find(i);
            if (!clusters.TryGetValue(root, out var list))
            {
                list = new List<int>();
                clusters[root] = list;
            }
            list.Add(i);
        }

        var groups = new List<DuplicateGroupDto>();
        int groupSeq = 1;

        foreach (var memberIndices in clusters.Values.Where(c => c.Count > 1))
        {
            // Order members by astrophotography quality descending (best to keep first)
            var orderedIdx = memberIndices
                .OrderByDescending(idx => items[idx].QualityScore)
                .ThenBy(idx => items[idx].Dto.CreatedUtc)
                .ToList();

            int keepIdx = orderedIdx[0];
            var keepItem = items[keepIdx];

            double bestGroupSim = 0.0;
            string groupPrimaryKind = "SIMILAR";
            string groupPrimaryLabel = " Capturas similares";
            long groupReclaimable = 0;

            var memberDtos = new List<DuplicateMemberDto>(orderedIdx.Count);
            for (int rank = 0; rank < orderedIdx.Count; rank++)
            {
                int curIdx = orderedIdx[rank];
                var cur = items[curIdx];
                bool isKeep = rank == 0;

                PairMatchInfo? matchToKeep = null;
                if (!isKeep)
                {
                    if (!pairMatches.TryGetValue((keepIdx, curIdx), out matchToKeep))
                    {
                        // Transitive cluster match: find strongest link to any member in this group
                        matchToKeep = orderedIdx
                            .Where(other => other != curIdx && pairMatches.ContainsKey((other, curIdx)))
                            .Select(other => pairMatches[(other, curIdx)])
                            .OrderByDescending(m => m.SimilarityPct)
                            .FirstOrDefault();
                    }
                    groupReclaimable += cur.DiskBytes;
                    if (matchToKeep is not null && matchToKeep.SimilarityPct >= bestGroupSim)
                    {
                        bestGroupSim = matchToKeep.SimilarityPct;
                        groupPrimaryKind = matchToKeep.Kind;
                        groupPrimaryLabel = matchToKeep.BadgeLabel;
                    }
                }

                memberDtos.Add(new DuplicateMemberDto
                {
                    Capture = cur.Dto,
                    RecommendedAction = isKeep ? "KEEP" : "DELETE",
                    QualityScore = Math.Round(cur.QualityScore, 1),
                    RecommendationReason = isKeep
                        ? BuildKeepReason(cur)
                        : (matchToKeep?.Reason ?? "Captura redundante no mesmo grupo"),
                    MatchKind = isKeep ? "REFERENCE" : (matchToKeep?.Kind ?? "SIMILAR"),
                    MatchBadge = isKeep ? "Manter ★" : (matchToKeep?.BadgeLabel ?? "Repetida"),
                    SimilarityPct = isKeep ? 100.0 : (matchToKeep?.SimilarityPct ?? 85.0),
                    VisualSimilarityPct = isKeep ? 100.0 : matchToKeep?.VisualSimilarityPct,
                    SkyOverlapPct = isKeep ? 100.0 : matchToKeep?.SkyOverlapPct,
                    CenterSepDeg = isKeep ? 0.0 : matchToKeep?.CenterSepDeg,
                    ExactSha256Match = !isKeep && (matchToKeep?.ExactSha256 ?? false),
                    DiskSizeBytes = cur.DiskBytes,
                    Sha256Short = cur.Sha256 is { Length: >= 12 } ? cur.Sha256[..12] : null
                });
            }

            groups.Add(new DuplicateGroupDto
            {
                GroupId = groupSeq++,
                PrimaryKind = groupPrimaryKind,
                PrimaryBadge = groupPrimaryLabel,
                MaxSimilarityPct = Math.Round(bestGroupSim, 1),
                RecommendedKeepId = keepItem.Dto.CaptureId,
                ReclaimableBytes = groupReclaimable,
                Members = memberDtos
            });
        }

        var sortedGroups = groups
            .OrderByDescending(g => g.PrimaryKind == "EXACT_HASH")
            .ThenByDescending(g => g.MaxSimilarityPct)
            .ThenByDescending(g => g.ReclaimableBytes)
            .ToList();

        for (int i = 0; i < sortedGroups.Count; i++)
        {
            sortedGroups[i].GroupId = i + 1;
        }

        return new DuplicateScanResultDto
        {
            Mode = mode,
            PerceptualEngineActive = perceptualHashes is { Count: > 0 },
            TotalCapturesScanned = captures.Count,
            DuplicateGroupCount = sortedGroups.Count,
            RemovableCapturesCount = sortedGroups.Sum(g => Math.Max(0, g.Members.Count - 1)),
            ReclaimableBytes = sortedGroups.Sum(g => g.ReclaimableBytes),
            Groups = sortedGroups
        };
    }

    private sealed record PreparedCapture(
        CaptureListItemDto Dto,
        string? Sha256,
        bool HasPHash,
        ulong PHashHi,
        ulong PHashLo,
        string? NormalizedStem,
        long DiskBytes,
        double QualityScore);

    private sealed record PairMatchInfo(
        string Kind,
        string BadgeLabel,
        string Reason,
        double SimilarityPct,
        double? VisualSimilarityPct,
        double? SkyOverlapPct,
        double? CenterSepDeg,
        bool ExactSha256);

    private static PairMatchInfo? EvaluatePair(
        PreparedCapture a,
        PreparedCapture b,
        string mode,
        int maxHammingBits,
        double minSkyOverlapPct,
        double maxCenterSepDeg,
        double maxFovDiffPct)
    {
        // 1. Exact SHA-256 byte-for-byte duplicate
        bool exactSha = !string.IsNullOrEmpty(a.Sha256) &&
                        string.Equals(a.Sha256, b.Sha256, StringComparison.OrdinalIgnoreCase);

        // 2. Perceptual 128-bit gradient hash similarity
        double? visualSimPct = null;
        int? hammingDist = null;
        if (a.HasPHash && b.HasPHash)
        {
            int dist = BitOperations.PopCount(a.PHashHi ^ b.PHashHi) +
                       BitOperations.PopCount(a.PHashLo ^ b.PHashLo);
            hammingDist = dist;
            visualSimPct = Math.Round((128.0 - dist) / 128.0 * 100.0, 1);
        }

        // 3. Astrometric WCS framing similarity
        double? centerSep = null;
        double? skyOverlap = null;
        double? fovDiffPct = null;
        if (a.Dto.SolvedRaDeg.HasValue && a.Dto.SolvedDecDeg.HasValue &&
            b.Dto.SolvedRaDeg.HasValue && b.Dto.SolvedDecDeg.HasValue)
        {
            double raA = a.Dto.SolvedRaDeg.Value, decA = a.Dto.SolvedDecDeg.Value;
            double raB = b.Dto.SolvedRaDeg.Value, decB = b.Dto.SolvedDecDeg.Value;
            centerSep = Math.Round(AngularSepDeg(raA, decA, raB, decB), 3);

            double diagA = GetSolvedDiagDeg(a.Dto);
            double diagB = GetSolvedDiagDeg(b.Dto);
            if (diagA > 0 && diagB > 0)
            {
                fovDiffPct = Math.Abs(diagA - diagB) / Math.Max(diagA, diagB) * 100.0;
            }

            if (centerSep.Value <= Math.Max(diagA, diagB) + 4.0)
            {
                skyOverlap = ComputeFootprintOverlapPct(a.Dto, b.Dto);
            }
        }

        if (exactSha)
        {
            return new PairMatchInfo(
                Kind: "EXACT_HASH",
                BadgeLabel: "Arquivo 100% Idêntico",
                Reason: "Mesmo arquivo exato bit a bit (SHA-256 idêntico)",
                SimilarityPct: 100.0,
                VisualSimilarityPct: visualSimPct ?? 100.0,
                SkyOverlapPct: skyOverlap,
                CenterSepDeg: centerSep,
                ExactSha256: true);
        }

        // 4. Exact telemetry / EXIF capture timestamp match
        bool sameCaptureTimestamp = false;
        if (!string.IsNullOrWhiteSpace(a.Dto.TimestampUtc) &&
            !string.IsNullOrWhiteSpace(b.Dto.TimestampUtc) &&
            string.Equals(a.Dto.TimestampUtc.Trim(), b.Dto.TimestampUtc.Trim(), StringComparison.OrdinalIgnoreCase))
        {
            sameCaptureTimestamp = true;
        }
        else if (a.Dto.DateSource is "EXIF" or "TELEMETRY" &&
                 b.Dto.DateSource is "EXIF" or "TELEMETRY" &&
                 !string.IsNullOrWhiteSpace(a.Dto.CapturedAt) &&
                 a.Dto.CapturedAt.Length >= 16 &&
                 string.Equals(a.Dto.CapturedAt, b.Dto.CapturedAt, StringComparison.Ordinal))
        {
            sameCaptureTimestamp = true;
        }

        if (sameCaptureTimestamp)
        {
            // Verify pointing/optics don't contradict (e.g. dual-camera rig firing simultaneously at different sky regions)
            bool skyContradicts = centerSep.HasValue && centerSep.Value > 3.0;
            if (!skyContradicts)
            {
                double sim = visualSimPct.HasValue ? Math.Max(97.0, visualSimPct.Value) : 98.0;
                return new PairMatchInfo(
                    Kind: "SAME_CAPTURE",
                    BadgeLabel: "Mesmo Instante de Captura",
                    Reason: "Mesmo carimbo exato de data/hora de captura (EXIF/Telemetria)",
                    SimilarityPct: sim,
                    VisualSimilarityPct: visualSimPct,
                    SkyOverlapPct: skyOverlap,
                    CenterSepDeg: centerSep,
                    ExactSha256: false);
            }
        }

        // 5. Visual perceptual duplicate (catches TIFF vs JPEG export, re-saved/re-compressed copies, failed-solve duplicates)
        if (hammingDist.HasValue && hammingDist.Value <= maxHammingBits && visualSimPct.HasValue)
        {
            bool skyContradicts = centerSep.HasValue && centerSep.Value > 5.0;
            if (!skyContradicts)
            {
                string badge = hammingDist.Value <= 6 ? "Visualmente Idêntica" : "Visual Muito Similar";
                string reason = $"Impressão visual {visualSimPct.Value.ToString("0.0", CultureInfo.InvariantCulture)}% similar" +
                                (a.Dto.FileFormat != b.Dto.FileFormat && a.Dto.FileFormat is not null && b.Dto.FileFormat is not null
                                    ? $" ({a.Dto.FileFormat} vs {b.Dto.FileFormat})"
                                    : string.Empty);
                return new PairMatchInfo(
                    Kind: "VISUAL_HASH",
                    BadgeLabel: badge,
                    Reason: reason,
                    SimilarityPct: visualSimPct.Value,
                    VisualSimilarityPct: visualSimPct,
                    SkyOverlapPct: skyOverlap,
                    CenterSepDeg: centerSep,
                    ExactSha256: false);
            }
        }

        // 6. Astrometric WCS framing duplicate (same sky coordinates & FOV)
        if (skyOverlap.HasValue && centerSep.HasValue &&
            skyOverlap.Value >= minSkyOverlapPct &&
            centerSep.Value <= maxCenterSepDeg &&
            (!fovDiffPct.HasValue || fovDiffPct.Value <= maxFovDiffPct))
        {
            string badge = skyOverlap.Value >= 95.0 ? "Mesmo Enquadramento WCS" : "Campo Celeste Repetido";
            string reason =
                $"Sobreposição celeste de {skyOverlap.Value.ToString("0.0", CultureInfo.InvariantCulture)}% (Δ centro {centerSep.Value.ToString("0.00", CultureInfo.InvariantCulture)}°)";
            return new PairMatchInfo(
                Kind: "SAME_SKY_FRAME",
                BadgeLabel: badge,
                Reason: reason,
                SimilarityPct: Math.Round(skyOverlap.Value, 1),
                VisualSimilarityPct: visualSimPct,
                SkyOverlapPct: skyOverlap,
                CenterSepDeg: centerSep,
                ExactSha256: false);
        }

        // 7. Normalized filename copy match (e.g. "orion_stack.tif" vs "orion_stack (1).tif") in standard/broad modes
        if (mode != "strict" &&
            !string.IsNullOrEmpty(a.NormalizedStem) &&
            string.Equals(a.NormalizedStem, b.NormalizedStem, StringComparison.OrdinalIgnoreCase))
        {
            bool sameDims = a.Dto.ImageWidth.HasValue && b.Dto.ImageWidth.HasValue &&
                            a.Dto.ImageWidth == b.Dto.ImageWidth &&
                            a.Dto.ImageHeight == b.Dto.ImageHeight;
            bool skyContradicts = centerSep.HasValue && centerSep.Value > 2.5;
            if (sameDims && !skyContradicts)
            {
                return new PairMatchInfo(
                    Kind: "SAME_FILENAME",
                    BadgeLabel: "Mesmo Nome / Resolução",
                    Reason: $"Mesmo nome-base de arquivo (\"{a.NormalizedStem}\") e mesma resolução",
                    SimilarityPct: visualSimPct ?? 90.0,
                    VisualSimilarityPct: visualSimPct,
                    SkyOverlapPct: skyOverlap,
                    CenterSepDeg: centerSep,
                    ExactSha256: false);
            }
        }

        return null;
    }

    private static double ComputeQualityScore(CaptureListItemDto cap, long diskBytes)
    {
        double score = 0.0;

        // 1. Astrometric pipeline status (solved & integrated is strongly preferred)
        score += cap.Status switch
        {
            "COMPLETED" => 1000.0,
            "PENDING" or "SOLVING_WCS" or "BLENDING_MOSAIC" or "GENERATING_TILES" => 400.0,
            _ => 0.0
        };

        if (cap.IsVisible) score += 40.0;

        // 2. Science image bit depth & lossless format
        int bits = cap.BitsPerSample ?? 8;
        if (bits >= 32) score += 260.0;
        else if (bits >= 16) score += 220.0;

        var fmt = (cap.FileFormat ?? Path.GetExtension(cap.ImageFileName)).ToUpperInvariant();
        if (fmt.Contains("TIFF") || fmt.Contains("TIF")) score += 160.0;
        else if (fmt.Contains("PNG")) score += 90.0;
        else if (fmt.Contains("WEBP")) score += 45.0;

        // 3. Astrometric quality (matched stars & lower RMS error)
        if (cap.MatchedStars is > 0)
        {
            score += Math.Min(150.0, cap.MatchedStars.Value * 1.8);
        }
        if (cap.RmsErrorArcsec is > 0 && double.IsFinite(cap.RmsErrorArcsec.Value))
        {
            score += Math.Max(0.0, 80.0 - Math.Min(80.0, cap.RmsErrorArcsec.Value * 6.0));
        }

        // 4. Total integration exposure & telemetry richness
        if (cap.TotalIntegrationSec is > 0 && double.IsFinite(cap.TotalIntegrationSec.Value))
        {
            score += Math.Min(180.0, Math.Log10(1.0 + cap.TotalIntegrationSec.Value) * 65.0);
        }
        if (cap.HasTelemetry) score += 55.0;

        // 5. Resolution & file richness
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

    private static string NormalizeMode(string? raw)
    {
        var m = (raw ?? string.Empty).Trim().ToLowerInvariant();
        return m is "strict" or "broad" ? m : "standard";
    }

    private static string? NormalizeFileNameStem(string? fileName)
    {
        if (string.IsNullOrWhiteSpace(fileName)) return null;
        var stem = Path.GetFileNameWithoutExtension(fileName).Trim();
        if (string.IsNullOrWhiteSpace(stem)) return null;

        var cleaned = CopySuffixRegex.Replace(stem, "").Trim();
        if (cleaned.Length < 4) return null;
        if (cleaned.Equals("stacked_linear", StringComparison.OrdinalIgnoreCase) ||
            cleaned.Equals("input", StringComparison.OrdinalIgnoreCase) ||
            cleaned.Equals("image", StringComparison.OrdinalIgnoreCase) ||
            cleaned.Equals("preview_stretched", StringComparison.OrdinalIgnoreCase))
        {
            return null;
        }
        return cleaned.ToLowerInvariant();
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

    private string? ComputeCachedSha256(string captureId, string? filePath)
    {
        if (string.IsNullOrWhiteSpace(filePath) || !File.Exists(filePath)) return null;
        try
        {
            var fi = new FileInfo(filePath);
            long ticks = fi.LastWriteTimeUtc.Ticks;
            long len = fi.Length;

            if (_shaCache.TryGetValue(captureId, out var cached) &&
                cached.LastWriteTicks == ticks &&
                cached.FileSize == len &&
                string.Equals(cached.FilePath, filePath, StringComparison.Ordinal))
            {
                return cached.Sha256Hex;
            }

            using var fs = new FileStream(
                filePath,
                FileMode.Open,
                FileAccess.Read,
                FileShare.ReadWrite | FileShare.Delete,
                bufferSize: 65536);
            var digest = SHA256.HashData(fs);
            var hex = Convert.ToHexString(digest).ToLowerInvariant();
            _shaCache[captureId] = new CachedFileHash(filePath, ticks, len, hex);
            return hex;
        }
        catch
        {
            return null;
        }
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

    private static bool TryParseHex128(string hex, out ulong hi, out ulong lo)
    {
        hi = 0;
        lo = 0;
        if (string.IsNullOrWhiteSpace(hex)) return false;
        var s = hex.Trim();
        if (s.Length != 32) return false;
        return ulong.TryParse(s.AsSpan(0, 16), NumberStyles.HexNumber, CultureInfo.InvariantCulture, out hi) &&
               ulong.TryParse(s.AsSpan(16, 16), NumberStyles.HexNumber, CultureInfo.InvariantCulture, out lo);
    }

    private static double GetSolvedDiagDeg(CaptureListItemDto dto)
    {
        if (dto.SolvedDiagonalDeg is > 0) return dto.SolvedDiagonalDeg.Value;
        if (dto.SolvedFovHorizontalDeg is > 0 && dto.SolvedFovVerticalDeg is > 0)
        {
            double h = dto.SolvedFovHorizontalDeg.Value;
            double v = dto.SolvedFovVerticalDeg.Value;
            return Math.Sqrt(h * h + v * v);
        }
        return 45.0;
    }

    private static double AngularSepDeg(double ra1, double dec1, double ra2, double dec2)
    {
        double r1 = ra1 * Math.PI / 180.0, d1 = dec1 * Math.PI / 180.0;
        double r2 = ra2 * Math.PI / 180.0, d2 = dec2 * Math.PI / 180.0;
        double dot = Math.Sin(d1) * Math.Sin(d2) + Math.Cos(d1) * Math.Cos(d2) * Math.Cos(r1 - r2);
        return Math.Acos(Math.Clamp(dot, -1.0, 1.0)) * 180.0 / Math.PI;
    }

    private static double? ComputeFootprintOverlapPct(CaptureListItemDto a, CaptureListItemDto b)
    {
        if (string.IsNullOrWhiteSpace(a.FootprintJson) || string.IsNullOrWhiteSpace(b.FootprintJson) ||
            !a.SolvedRaDeg.HasValue || !a.SolvedDecDeg.HasValue ||
            !b.SolvedRaDeg.HasValue || !b.SolvedDecDeg.HasValue)
        {
            return null;
        }

        double raA = a.SolvedRaDeg.Value * Math.PI / 180.0, decA = a.SolvedDecDeg.Value * Math.PI / 180.0;
        double raB = b.SolvedRaDeg.Value * Math.PI / 180.0, decB = b.SolvedDecDeg.Value * Math.PI / 180.0;
        double mx = Math.Cos(decA) * Math.Cos(raA) + Math.Cos(decB) * Math.Cos(raB);
        double my = Math.Cos(decA) * Math.Sin(raA) + Math.Cos(decB) * Math.Sin(raB);
        double mz = Math.Sin(decA) + Math.Sin(decB);
        double mLen = Math.Sqrt(mx * mx + my * my + mz * mz);
        if (mLen < 1e-6) return null;

        double cRa = ((Math.Atan2(my, mx) * 180.0 / Math.PI) % 360.0 + 360.0) % 360.0;
        double cDec = Math.Asin(Math.Clamp(mz / mLen, -1.0, 1.0)) * 180.0 / Math.PI;

        var polyA = ProjectFootprintGnomonic(a.FootprintJson, cRa, cDec);
        var polyB = ProjectFootprintGnomonic(b.FootprintJson, cRa, cDec);
        if (polyA is null || polyB is null) return null;

        double minX = Math.Min(polyA.Min(p => p.X), polyB.Min(p => p.X));
        double maxX = Math.Max(polyA.Max(p => p.X), polyB.Max(p => p.X));
        double minY = Math.Min(polyA.Min(p => p.Y), polyB.Min(p => p.Y));
        double maxY = Math.Max(polyA.Max(p => p.Y), polyB.Max(p => p.Y));

        const int gridN = 28;
        int cntA = 0, cntB = 0, cntBoth = 0;
        for (int gy = 0; gy < gridN; gy++)
        {
            double py = minY + (maxY - minY) * (gy + 0.5) / gridN;
            for (int gx = 0; gx < gridN; gx++)
            {
                double px = minX + (maxX - minX) * (gx + 0.5) / gridN;
                bool inA = PointInPolygon2D(px, py, polyA);
                bool inB = PointInPolygon2D(px, py, polyB);
                if (inA) cntA++;
                if (inB) cntB++;
                if (inA && inB) cntBoth++;
            }
        }
        if (cntBoth == 0 || cntA == 0 || cntB == 0) return 0.0;
        double pctA = 100.0 * cntBoth / cntA;
        double pctB = 100.0 * cntBoth / cntB;
        return Math.Round(Math.Min(pctA, pctB), 1);
    }

    private static List<(double X, double Y)>? ProjectFootprintGnomonic(string footprintJson, double cRaDeg, double cDecDeg)
    {
        try
        {
            var raw = JsonSerializer.Deserialize<List<List<double>>>(footprintJson);
            if (raw is null || raw.Count < 3) return null;
            double r0 = cRaDeg * Math.PI / 180.0, d0 = cDecDeg * Math.PI / 180.0;
            double sd0 = Math.Sin(d0), cd0 = Math.Cos(d0);
            var pts = new List<(double X, double Y)>(raw.Count);
            foreach (var pt in raw)
            {
                if (pt.Count < 2) continue;
                double r = pt[0] * Math.PI / 180.0, d = pt[1] * Math.PI / 180.0;
                double sd = Math.Sin(d), cd = Math.Cos(d), dr = r - r0;
                double cosC = sd0 * sd + cd0 * cd * Math.Cos(dr);
                if (cosC <= 0.05) return null;
                pts.Add(((cd * Math.Sin(dr)) / cosC, (cd0 * sd - sd0 * cd * Math.Cos(dr)) / cosC));
            }
            return pts.Count >= 3 ? pts : null;
        }
        catch
        {
            return null;
        }
    }

    private static bool PointInPolygon2D(double px, double py, List<(double X, double Y)> poly)
    {
        bool inside = false;
        int n = poly.Count;
        for (int i = 0, j = n - 1; i < n; j = i++)
        {
            var (xi, yi) = poly[i];
            var (xj, yj) = poly[j];
            if (((yi > py) != (yj > py)) && (px < (xj - xi) * (py - yi) / ((yj - yi) + 1e-12) + xi))
                inside = !inside;
        }
        return inside;
    }
}
