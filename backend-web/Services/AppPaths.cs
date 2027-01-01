namespace AstroObservatory.Services;

/// <summary>
/// Central registry of every on-disk location used by the backend (resolved once at startup).
/// Honors ASTRO_DATA_DIR so tests can run against an isolated data folder.
/// </summary>
public sealed class AppPaths
{
    public AppPaths(string contentRootPath)
    {
        RepoRoot = Path.GetFullPath(Path.Combine(contentRootPath, ".."));
        var envDataDir = Environment.GetEnvironmentVariable("ASTRO_DATA_DIR");
        DataDir = Path.GetFullPath(string.IsNullOrWhiteSpace(envDataDir) ? Path.Combine(RepoRoot, "data") : envDataDir);

        CapturesDir = Path.Combine(DataDir, "captures");
        SolvedDir = Path.Combine(DataDir, "solved");
        MosaicTilesDir = Path.Combine(DataDir, "mosaic_tiles");
        MosaicChunksDir = Path.Combine(DataDir, "mosaic_state", "chunks");
        MosaicMetaPath = Path.Combine(DataDir, "mosaic_state", "mosaic_meta.json");
        DeepSkyJsonPath = Path.Combine(DataDir, "deep_sky_catalog.json");
        StarCatalogPath = Path.Combine(DataDir, "star_catalog.db");
        DbPath = Path.Combine(DataDir, "observatory.db");
        ExportsDir = Path.Combine(DataDir, "exports");
        HipsDir = Path.Combine(DataDir, "hips");
        ApkDir = Path.Combine(DataDir, "apk");
        AndroidDistDir = Path.Combine(RepoRoot, "android-astrostacker", "dist");
        AndroidBuildApkDir = Path.Combine(RepoRoot, "android-astrostacker", "app", "build", "outputs", "apk");
        SetupTokenPath = Path.Combine(DataDir, "setup_token.txt");
        InternalTokenPath = Path.Combine(DataDir, ".internal_token");

        CapturesDirFull = WithTrailingSeparator(CapturesDir);
        SolvedDirFull = WithTrailingSeparator(SolvedDir);
        ExportsDirFull = WithTrailingSeparator(ExportsDir);
        ApkDirFull = WithTrailingSeparator(ApkDir);
    }

    public string RepoRoot { get; }
    public string DataDir { get; }
    public string CapturesDir { get; }
    public string SolvedDir { get; }
    public string MosaicTilesDir { get; }
    public string MosaicChunksDir { get; }
    public string MosaicMetaPath { get; }
    public string DeepSkyJsonPath { get; }
    public string StarCatalogPath { get; }
    public string DbPath { get; }
    public string ExportsDir { get; }
    public string HipsDir { get; }
    public string ApkDir { get; }
    public string AndroidDistDir { get; }
    public string AndroidBuildApkDir { get; }
    public string SetupTokenPath { get; }
    public string InternalTokenPath { get; }

    /// <summary>Normalized absolute directory paths ending with a separator (for containment checks).</summary>
    public string CapturesDirFull { get; }
    public string SolvedDirFull { get; }
    public string ExportsDirFull { get; }
    public string ApkDirFull { get; }

    public void EnsureDirectories()
    {
        Directory.CreateDirectory(DataDir);
        Directory.CreateDirectory(CapturesDir);
        Directory.CreateDirectory(SolvedDir);
        Directory.CreateDirectory(MosaicTilesDir);
        Directory.CreateDirectory(ExportsDir);
        Directory.CreateDirectory(HipsDir);
        Directory.CreateDirectory(ApkDir);
    }

    private static string WithTrailingSeparator(string dir) =>
        Path.GetFullPath(dir).TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar) + Path.DirectorySeparatorChar;
}

/// <summary>Resolved public web endpoint information (port/scheme) used for LAN URL hints.</summary>
public sealed record WebHostInfo(int Port, string Scheme, bool HttpsEnabled);
