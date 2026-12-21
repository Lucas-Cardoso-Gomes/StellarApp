namespace AstroObservatory.Services;

public static class PathSafety
{
    public static bool IsSafeCaptureId(string? id)
    {
        if (string.IsNullOrWhiteSpace(id)) return false;
        if (id.Length > 80) return false;
        if (id is "." or "..") return false;
        foreach (var ch in id)
        {
            if (!char.IsAsciiLetterOrDigit(ch) && ch is not ('-' or '_'))
                return false;
        }
        return true;
    }

    /// <summary>Resolves <paramref name="relativeSegment"/> under a base directory (with trailing separator) without escaping it.</summary>
    public static bool TryResolveChildPath(string normalizedBaseDirWithSlash, string relativeSegment, out string fullPath)
    {
        fullPath = string.Empty;
        if (string.IsNullOrWhiteSpace(relativeSegment)) return false;
        try
        {
            var combined = Path.GetFullPath(Path.Combine(normalizedBaseDirWithSlash, relativeSegment));
            if (!IsStrictlyInside(normalizedBaseDirWithSlash, combined)) return false;
            fullPath = combined;
            return true;
        }
        catch
        {
            return false;
        }
    }

    /// <summary>True when <paramref name="candidatePath"/> (absolute or relative) resolves strictly inside the base directory.</summary>
    public static bool IsPathInside(string normalizedBaseDirWithSlash, string? candidatePath, out string fullPath)
    {
        fullPath = string.Empty;
        if (string.IsNullOrWhiteSpace(candidatePath)) return false;
        try
        {
            var full = Path.GetFullPath(candidatePath);
            if (!IsStrictlyInside(normalizedBaseDirWithSlash, full)) return false;
            fullPath = full;
            return true;
        }
        catch
        {
            return false;
        }
    }

    private static bool IsStrictlyInside(string baseWithSlash, string full)
    {
        if (!full.StartsWith(baseWithSlash, StringComparison.OrdinalIgnoreCase)) return false;
        var normalized = full.TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar) + Path.DirectorySeparatorChar;
        return !string.Equals(normalized, baseWithSlash, StringComparison.OrdinalIgnoreCase);
    }
}

public static class SharedFileIO
{
    /// <summary>Opens a file for reading while allowing the Python engine to concurrently replace/delete it.</summary>
    public static FileStream OpenSharedRead(string path, int bufferSize = 16384) =>
        new(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete, bufferSize, useAsync: true);

    public static async Task<byte[]?> TryReadAllBytesSharedAsync(string path)
    {
        try
        {
            if (!File.Exists(path)) return null;
            await using var fs = OpenSharedRead(path);
            using var ms = new MemoryStream((int)Math.Min(fs.Length, 4 * 1024 * 1024));
            await fs.CopyToAsync(ms);
            return ms.ToArray();
        }
        catch (IOException)
        {
            return null;
        }
        catch (UnauthorizedAccessException)
        {
            return null;
        }
    }

    public static async Task<string?> TryReadAllTextSharedAsync(string path)
    {
        var bytes = await TryReadAllBytesSharedAsync(path);
        return bytes is null ? null : System.Text.Encoding.UTF8.GetString(bytes);
    }

    public static async Task SafeDeleteDirectoryAsync(string path)
    {
        for (int attempt = 0; attempt < 5; attempt++)
        {
            try
            {
                if (Directory.Exists(path))
                    Directory.Delete(path, true);
                return;
            }
            catch (IOException) when (attempt < 4)
            {
                await Task.Delay(50 * (attempt + 1));
            }
            catch (UnauthorizedAccessException) when (attempt < 4)
            {
                await Task.Delay(50 * (attempt + 1));
            }
            catch
            {
                return;
            }
        }
    }
}
