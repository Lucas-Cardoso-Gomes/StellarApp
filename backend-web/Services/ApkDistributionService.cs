using System.IO.Compression;
using System.Security.Cryptography;
using System.Text.RegularExpressions;

namespace AstroObservatory.Services;

public sealed record ApkArtifactInfo(
    string FullPath,
    string FileName,
    string? VersionHint,
    long SizeBytes,
    string Sha256,
    DateTime UpdatedUtc,
    string Source);

/// <summary>
/// Locates, validates, caches metadata for, and manages the AstroStacker Android APK served by the observatory web UI.
/// Search priority:
///   1. data/apk/ (managed directory, populated via admin upload or manual copy)
///   2. android-astrostacker/dist/ (distribution output)
///   3. android-astrostacker/app/build/outputs/apk/release|debug/ (Gradle build output)
/// </summary>
public sealed partial class ApkDistributionService
{
    public const string ApkContentType = "application/vnd.android.package-archive";
    public const long MaxApkBytes = 256L * 1024 * 1024;

    private readonly AppPaths _paths;
    private readonly object _cacheLock = new();
    private CacheEntry? _cached;

    private sealed record CacheEntry(string FullPath, long SizeBytes, long LastWriteTicksUtc, ApkArtifactInfo Info);

    public ApkDistributionService(AppPaths paths)
    {
        _paths = paths;
    }

    public ApkArtifactInfo? GetActiveApk()
    {
        var candidate = FindBestCandidate();
        if (candidate is null)
        {
            lock (_cacheLock) _cached = null;
            return null;
        }

        var (file, source) = candidate.Value;
        long len = file.Length;
        long mtimeTicks = file.LastWriteTimeUtc.Ticks;

        lock (_cacheLock)
        {
            if (_cached is not null &&
                string.Equals(_cached.FullPath, file.FullName, StringComparison.OrdinalIgnoreCase) &&
                _cached.SizeBytes == len &&
                _cached.LastWriteTicksUtc == mtimeTicks)
            {
                return _cached.Info;
            }
        }

        if (!HasZipSignature(file.FullName))
            return null;

        string sha256;
        try
        {
            sha256 = ComputeSha256Hex(file.FullName);
        }
        catch
        {
            return null;
        }

        var info = new ApkArtifactInfo(
            FullPath: file.FullName,
            FileName: file.Name,
            VersionHint: ExtractVersionHint(file.Name),
            SizeBytes: len,
            Sha256: sha256,
            UpdatedUtc: DateTime.SpecifyKind(file.LastWriteTimeUtc, DateTimeKind.Utc),
            Source: source);

        lock (_cacheLock)
        {
            _cached = new CacheEntry(file.FullName, len, mtimeTicks, info);
        }

        return info;
    }

    public async Task<(ApkArtifactInfo? Info, string? Error)> SaveUploadedApkAsync(IFormFile file, CancellationToken ct)
    {
        if (file is null || file.Length <= 0)
            return (null, "Arquivo APK vazio ou ausente.");

        if (file.Length > MaxApkBytes)
            return (null, $"Arquivo APK excede o limite de {MaxApkBytes / (1024 * 1024)} MB.");

        var rawName = Path.GetFileName(file.FileName ?? string.Empty);
        if (!rawName.EndsWith(".apk", StringComparison.OrdinalIgnoreCase))
            return (null, "Extensão inválida. Envie um arquivo com extensão .apk.");

        var safeName = SanitizeApkFileName(rawName);
        Directory.CreateDirectory(_paths.ApkDir);

        var tempPath = Path.Combine(_paths.ApkDir, $".upload_{Guid.NewGuid():N}.tmp");
        try
        {
            await using (var fs = new FileStream(tempPath, FileMode.CreateNew, FileAccess.Write, FileShare.None, 81920, useAsync: true))
            {
                await file.CopyToAsync(fs, ct);
            }

            if (!IsValidApkArchive(tempPath))
            {
                TryDeleteFile(tempPath);
                return (null, "O arquivo enviado não é um pacote Android APK válido (AndroidManifest.xml ausente ou arquivo corrompido).");
            }

            var targetPath = Path.GetFullPath(Path.Combine(_paths.ApkDir, safeName));
            if (!targetPath.StartsWith(_paths.ApkDirFull, StringComparison.OrdinalIgnoreCase))
            {
                TryDeleteFile(tempPath);
                return (null, "Nome de arquivo inválido.");
            }

            // Replace existing APKs in data/apk/ so only the newly uploaded APK is active
            foreach (var existing in Directory.EnumerateFiles(_paths.ApkDir, "*.apk", SearchOption.TopDirectoryOnly))
            {
                if (!string.Equals(Path.GetFullPath(existing), targetPath, StringComparison.OrdinalIgnoreCase))
                {
                    TryDeleteFile(existing);
                }
            }

            File.Move(tempPath, targetPath, overwrite: true);

            lock (_cacheLock) _cached = null;
            var info = GetActiveApk();
            return info is not null
                ? (info, null)
                : (null, "Falha ao ler o APK salvo.");
        }
        catch (OperationCanceledException)
        {
            TryDeleteFile(tempPath);
            throw;
        }
        catch (Exception ex)
        {
            TryDeleteFile(tempPath);
            return (null, $"Erro ao salvar APK: {ex.Message}");
        }
    }

    public int DeleteManagedApks()
    {
        int removed = 0;
        if (Directory.Exists(_paths.ApkDir))
        {
            foreach (var file in Directory.EnumerateFiles(_paths.ApkDir, "*.apk", SearchOption.TopDirectoryOnly))
            {
                if (TryDeleteFile(file)) removed++;
            }
        }
        lock (_cacheLock) _cached = null;
        return removed;
    }

    private (FileInfo File, string Source)? FindBestCandidate()
    {
        var roots = new (string Dir, string Source)[]
        {
            (_paths.ApkDir, "data/apk"),
            (_paths.AndroidDistDir, "android-astrostacker/dist"),
            (Path.Combine(_paths.AndroidBuildApkDir, "release"), "gradle-release"),
            (Path.Combine(_paths.AndroidBuildApkDir, "debug"), "gradle-debug"),
        };

        foreach (var (dir, source) in roots)
        {
            if (!Directory.Exists(dir)) continue;
            FileInfo? best = null;
            try
            {
                best = new DirectoryInfo(dir)
                    .EnumerateFiles("*.apk", SearchOption.TopDirectoryOnly)
                    .Where(f => f.Length > 1024 && !f.Name.EndsWith("-unsigned.apk", StringComparison.OrdinalIgnoreCase))
                    .OrderByDescending(f => f.LastWriteTimeUtc)
                    .FirstOrDefault();
            }
            catch
            {
                continue;
            }

            if (best is not null)
                return (best, source);
        }

        return null;
    }

    private static bool HasZipSignature(string path)
    {
        try
        {
            Span<byte> magic = stackalloc byte[4];
            using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read);
            return fs.Read(magic) == 4 &&
                   magic[0] == 0x50 && magic[1] == 0x4B &&
                   magic[2] == 0x03 && magic[3] == 0x04;
        }
        catch
        {
            return false;
        }
    }

    private static bool IsValidApkArchive(string path)
    {
        if (!HasZipSignature(path)) return false;
        try
        {
            using var archive = ZipFile.OpenRead(path);
            return archive.Entries.Any(e =>
                string.Equals(e.FullName, "AndroidManifest.xml", StringComparison.Ordinal));
        }
        catch
        {
            return false;
        }
    }

    private static string ComputeSha256Hex(string path)
    {
        using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 81920);
        using var sha = SHA256.Create();
        var hash = sha.ComputeHash(fs);
        return Convert.ToHexString(hash).ToLowerInvariant();
    }

    private static string SanitizeApkFileName(string rawName)
    {
        var stem = Path.GetFileNameWithoutExtension(rawName);
        stem = UnsafeNameCharsRegex().Replace(stem, "_").Trim('_', '.', '-');
        if (string.IsNullOrWhiteSpace(stem))
            stem = "AstroStacker";
        if (stem.Length > 80)
            stem = stem[..80];
        return stem + ".apk";
    }

    private static string? ExtractVersionHint(string fileName)
    {
        var stem = Path.GetFileNameWithoutExtension(fileName);
        var m = VersionRegex().Match(stem);
        return m.Success ? m.Groups[1].Value : null;
    }

    private static bool TryDeleteFile(string path)
    {
        try
        {
            if (File.Exists(path)) File.Delete(path);
            return true;
        }
        catch
        {
            return false;
        }
    }

    [GeneratedRegex(@"[^A-Za-z0-9._-]+")]
    private static partial Regex UnsafeNameCharsRegex();

    [GeneratedRegex(@"(?:^|[-_vV])(\d+\.\d+(?:\.\d+)?(?:-[A-Za-z0-9.]+)?)")]
    private static partial Regex VersionRegex();
}
