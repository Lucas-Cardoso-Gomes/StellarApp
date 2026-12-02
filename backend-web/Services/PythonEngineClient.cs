namespace AstroObservatory.Services;

public class PythonEngineClient
{
    private readonly HttpClient _http;
    private readonly ILogger<PythonEngineClient> _logger;

    public PythonEngineClient(HttpClient http, ILogger<PythonEngineClient> logger)
    {
        _http = http;
        _logger = logger;
    }

    public async Task<bool> IsHealthyAsync(CancellationToken ct = default)
    {
        try
        {
            using var resp = await _http.GetAsync("/health", ct);
            return resp.IsSuccessStatusCode;
        }
        catch
        {
            return false;
        }
    }

    public async Task<bool> EnqueueCaptureAsync(string captureId, CancellationToken ct = default)
    {
        try
        {
            using var resp = await _http.PostAsync($"/process/{Uri.EscapeDataString(captureId)}", null, ct);
            return resp.IsSuccessStatusCode;
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to enqueue capture {CaptureId} to Python engine", captureId);
            return false;
        }
    }

    public async Task<bool> TriggerMosaicReprocessAsync(CancellationToken ct = default)
    {
        try
        {
            using var resp = await _http.PostAsync("/mosaic/reprocess", null, ct);
            return resp.IsSuccessStatusCode;
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to trigger mosaic reprocess on Python engine");
            return false;
        }
    }
}
