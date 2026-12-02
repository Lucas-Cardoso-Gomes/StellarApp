namespace AstroObservatory.Services;

public class BlankTileProvider
{
    private readonly string _blankTilePath;
    private byte[]? _cachedBytes;
    private readonly object _lock = new();

    public BlankTileProvider(string mosaicTilesDir)
    {
        _blankTilePath = Path.Combine(mosaicTilesDir, "blank_tile.jpg");
    }

    public byte[] GetBlankTileBytes()
    {
        if (_cachedBytes != null) return _cachedBytes;
        lock (_lock)
        {
            if (_cachedBytes != null) return _cachedBytes;
            if (File.Exists(_blankTilePath))
            {
                _cachedBytes = File.ReadAllBytes(_blankTilePath);
                return _cachedBytes;
            }
            // Minimal valid 1x1 dark-sky JPEG fallback if tile_generator hasn't initialized yet
            _cachedBytes = Convert.FromBase64String(
                "/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////wgALCAABAAEBAREA/8QAFBABAAAAAAAAAAAAAAAAAAAAAP/aAAgBAQABPxA="
            );
            return _cachedBytes;
        }
    }
}
