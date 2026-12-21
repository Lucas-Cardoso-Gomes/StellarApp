using System.Globalization;
using System.Net.Http.Json;
using System.Text.Json;
using AstroObservatory.Models;

namespace AstroObservatory.Services;

public sealed record ProxyJsonResponse(int StatusCode, string Body, string ContentType);

public class PythonEngineClient
{
    public const string ExpectedServiceId = "astro-observatory-engine";
    public const string FastClientName = "PythonEngineFast";
    public const string LongClientName = "PythonEngineLong";

    private readonly IHttpClientFactory _httpFactory;
    private readonly VersionTracker _versions;
    private readonly ILogger<PythonEngineClient> _logger;
    private readonly string _baseUrl;

    public PythonEngineClient(
        IHttpClientFactory httpFactory,
        VersionTracker versions,
        ILogger<PythonEngineClient> logger)
    {
        _httpFactory = httpFactory;
        _versions = versions;
        _logger = logger;
        var client = _httpFactory.CreateClient(FastClientName);
        _baseUrl = client.BaseAddress?.ToString().TrimEnd('/') ?? "http://127.0.0.1:8011";
    }

    public string BaseUrl => _baseUrl;

    private HttpClient FastHttp => _httpFactory.CreateClient(FastClientName);
    private HttpClient LongHttp => _httpFactory.CreateClient(LongClientName);

    private static HardwareStatusDto? ParseHardwareStatus(JsonElement el)
    {
        if (el.ValueKind != JsonValueKind.Object) return null;
        string GetStr(string name, string fallback = "") =>
            el.TryGetProperty(name, out var p) && p.ValueKind == JsonValueKind.String ? (p.GetString() ?? fallback) : fallback;
        string? GetNullableStr(string name) =>
            el.TryGetProperty(name, out var p) && p.ValueKind == JsonValueKind.String ? p.GetString() : null;
        bool GetBool(string name) =>
            el.TryGetProperty(name, out var p) && (p.ValueKind == JsonValueKind.True || p.ValueKind == JsonValueKind.False) && p.GetBoolean();
        int GetInt(string name) =>
            el.TryGetProperty(name, out var p) && p.TryGetInt32(out var v) ? v : 0;

        return new HardwareStatusDto
        {
            RequestedMode = GetStr("requested_mode", "auto"),
            ActiveBackend = GetStr("active_backend", "cpu"),
            UsingGpu = GetBool("using_gpu"),
            GpuAvailable = GetBool("gpu_available"),
            DeviceName = GetStr("device_name", "CPU"),
            DeviceVendor = GetStr("device_vendor", "CPU"),
            DriverVersion = GetStr("driver_version"),
            OpenClVersion = GetStr("opencl_version"),
            ComputeUnits = GetInt("compute_units"),
            GlobalMemMb = GetInt("global_mem_mb"),
            MaxAllocMb = GetInt("max_alloc_mb"),
            HostUnifiedMemory = GetBool("host_unified_memory"),
            HardwareProfile = GetStr("hardware_profile"),
            StripRows = GetInt("strip_rows"),
            RecommendedCpuWorkers = GetInt("recommended_cpu_workers"),
            TuningSummary = GetStr("tuning_summary"),
            CpuThreads = GetInt("cpu_threads"),
            FallbackActive = GetBool("fallback_active"),
            FallbackReason = GetNullableStr("fallback_reason"),
            GpuOpsCount = GetInt("gpu_ops_count"),
            CpuFallbackOpsCount = GetInt("cpu_fallback_ops_count"),
        };
    }

    private static ReprocessStatusDto? ParseReprocessStatus(JsonElement el)
    {
        if (el.ValueKind != JsonValueKind.Object) return null;
        string GetStr(string name, string fallback = "") =>
            el.TryGetProperty(name, out var p) && p.ValueKind == JsonValueKind.String ? (p.GetString() ?? fallback) : fallback;
        string? GetNullableStr(string name) =>
            el.TryGetProperty(name, out var p) && p.ValueKind == JsonValueKind.String ? p.GetString() : null;
        int GetInt(string name) =>
            el.TryGetProperty(name, out var p) && p.ValueKind == JsonValueKind.Number && p.TryGetInt32(out var v) ? v : 0;
        long GetLong(string name) =>
            el.TryGetProperty(name, out var p) && p.ValueKind == JsonValueKind.Number && p.TryGetInt64(out var v) ? v : 0;
        long? GetNullableLong(string name) =>
            el.TryGetProperty(name, out var p) && p.ValueKind == JsonValueKind.Number && p.TryGetInt64(out var v) ? v : null;
        double GetDouble(string name) =>
            el.TryGetProperty(name, out var p) && p.ValueKind == JsonValueKind.Number && p.TryGetDouble(out var v) ? v : 0.0;

        return new ReprocessStatusDto
        {
            State = GetStr("state", "idle"),
            JobId = GetInt("job_id"),
            Phase = GetStr("phase", ""),
            TotalCaptures = GetInt("total_captures"),
            ProcessedCaptures = GetInt("processed_captures"),
            SkippedCaptures = GetInt("skipped_captures"),
            ActiveChunks = GetInt("active_chunks"),
            SkyCoveragePct = GetDouble("sky_coverage_pct"),
            MosaicVersion = GetLong("mosaic_version"),
            ErrorMessage = GetNullableStr("error_message"),
            StartedAtMs = GetNullableLong("started_at_ms"),
            FinishedAtMs = GetNullableLong("finished_at_ms"),
        };
    }

    /// <summary>Short-timeout (3s) health & status query to the Python engine.</summary>
    public async Task<(bool Online, bool Busy, string? ActiveJob, int QueueSize, HardwareStatusDto? Hardware, ReprocessStatusDto? ReprocessStatus)>
        GetEngineStatusWithHardwareAsync(CancellationToken ct = default)
    {
        try
        {
            using var resp = await FastHttp.GetAsync("/health", ct);
            if (!resp.IsSuccessStatusCode)
            {
                _versions.UpdateEngineStatus(false, false);
                return (false, false, null, 0, null, null);
            }

            var raw = await resp.Content.ReadAsStringAsync(ct);
            using var doc = JsonDocument.Parse(raw);
            var root = doc.RootElement;
            if (!root.TryGetProperty("service", out var svc) ||
                svc.ValueKind != JsonValueKind.String ||
                !string.Equals(svc.GetString(), ExpectedServiceId, StringComparison.Ordinal))
            {
                _logger.LogWarning(
                    "Unexpected service responding on {BaseUrl}/health (expected {ExpectedServiceId})",
                    BaseUrl, ExpectedServiceId);
                _versions.UpdateEngineStatus(false, false);
                return (false, false, null, 0, null, null);
            }

            var activeJob = root.TryGetProperty("active_job", out var aj) && aj.ValueKind == JsonValueKind.String
                ? aj.GetString()
                : null;
            var queueSize = root.TryGetProperty("queue_size", out var qs) && qs.TryGetInt32(out var qv)
                ? qv
                : 0;
            HardwareStatusDto? hw = root.TryGetProperty("hardware", out var hwProp)
                ? ParseHardwareStatus(hwProp)
                : null;
            ReprocessStatusDto? rep = root.TryGetProperty("reprocess_status", out var repProp)
                ? ParseReprocessStatus(repProp)
                : null;

            bool busy = !string.IsNullOrEmpty(activeJob) || queueSize > 0;
            _versions.UpdateEngineStatus(true, busy);
            return (true, busy, activeJob, queueSize, hw, rep);
        }
        catch
        {
            _versions.UpdateEngineStatus(false, false);
            return (false, false, null, 0, null, null);
        }
    }

    public async Task<HardwareStatusDto?> GetHardwareStatusAsync(CancellationToken ct = default)
    {
        try
        {
            using var resp = await FastHttp.GetAsync("/hardware/status", ct);
            if (!resp.IsSuccessStatusCode) return null;
            var raw = await resp.Content.ReadAsStringAsync(ct);
            using var doc = JsonDocument.Parse(raw);
            return ParseHardwareStatus(doc.RootElement);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to fetch hardware status from Python engine");
            return null;
        }
    }

    public async Task<HardwareStatusDto?> SetHardwareModeAsync(string mode, CancellationToken ct = default)
    {
        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(TimeSpan.FromSeconds(15));
            using var resp = await LongHttp.PutAsJsonAsync("/hardware/mode", new { mode }, cts.Token);
            if (!resp.IsSuccessStatusCode) return null;
            var raw = await resp.Content.ReadAsStringAsync(cts.Token);
            using var doc = JsonDocument.Parse(raw);
            return ParseHardwareStatus(doc.RootElement);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to update hardware acceleration mode on Python engine");
            return null;
        }
    }

    public async Task<Dictionary<string, string>?> GetPixelHashesAsync(CancellationToken ct = default)
    {
        try
        {
            using var resp = await LongHttp.GetAsync("/captures/pixel-hashes", ct);
            if (!resp.IsSuccessStatusCode) return null;
            var raw = await resp.Content.ReadAsStringAsync(ct);
            using var doc = JsonDocument.Parse(raw);
            if (!doc.RootElement.TryGetProperty("hashes", out var hProp) || hProp.ValueKind != JsonValueKind.Object)
                return null;

            var dict = new Dictionary<string, string>(StringComparer.Ordinal);
            foreach (var kv in hProp.EnumerateObject())
            {
                if (kv.Value.ValueKind == JsonValueKind.String && !string.IsNullOrWhiteSpace(kv.Value.GetString()))
                {
                    dict[kv.Name] = kv.Value.GetString()!;
                }
            }
            return dict;
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to fetch pixel hashes from Python engine");
            return null;
        }
    }

    public async Task<JsonElement?> GetOverlapsAsync(CancellationToken ct = default)
    {
        try
        {
            using var resp = await LongHttp.GetAsync("/captures/overlaps", ct);
            if (!resp.IsSuccessStatusCode) return null;
            var raw = await resp.Content.ReadAsStringAsync(ct);
            return JsonSerializer.Deserialize<JsonElement>(raw);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to fetch overlaps from Python engine");
            return null;
        }
    }

    public async Task<bool> EnqueueCaptureAsync(string captureId, CancellationToken ct = default)
    {
        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(TimeSpan.FromSeconds(10));
            using var resp = await LongHttp.PostAsync($"/process/{Uri.EscapeDataString(captureId)}", null, cts.Token);
            if (resp.IsSuccessStatusCode)
            {
                _versions.UpdateEngineStatus(true, true);
                return true;
            }
            return false;
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to enqueue capture {CaptureId} to Python engine", captureId);
            return false;
        }
    }

    public async Task<(bool Ok, int JobId, int QueueSize, int RecoveredPending, ReprocessStatusDto? ReprocessStatus)>
        TriggerMosaicReprocessDetailedAsync(CancellationToken ct = default)
    {
        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(TimeSpan.FromSeconds(15));
            using var resp = await LongHttp.PostAsync("/mosaic/reprocess", null, cts.Token);
            if (!resp.IsSuccessStatusCode) return (false, 0, 0, 0, null);
            var raw = await resp.Content.ReadAsStringAsync(cts.Token);
            using var doc = JsonDocument.Parse(raw);
            var root = doc.RootElement;
            int jobId = root.TryGetProperty("job_id", out var jp) && jp.TryGetInt32(out var jv) ? jv : 0;
            int queueSize = root.TryGetProperty("queue_size", out var qp) && qp.TryGetInt32(out var qv) ? qv : 0;
            int recovered = root.TryGetProperty("recovered_pending", out var rp) && rp.TryGetInt32(out var rv) ? rv : 0;
            ReprocessStatusDto? rep = root.TryGetProperty("reprocess_status", out var rsp)
                ? ParseReprocessStatus(rsp)
                : null;
            _versions.UpdateEngineStatus(true, true);
            return (true, jobId, queueSize, recovered, rep);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to trigger mosaic reprocess on Python engine");
            return (false, 0, 0, 0, null);
        }
    }

    public async Task<bool> ProcessPendingCapturesAsync(CancellationToken ct = default)
    {
        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(TimeSpan.FromSeconds(10));
            using var resp = await LongHttp.PostAsync("/captures/process-pending", null, cts.Token);
            if (resp.IsSuccessStatusCode)
            {
                _versions.UpdateEngineStatus(true, true);
                return true;
            }
            return false;
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to trigger process-pending on Python engine");
            return false;
        }
    }

    // ---- Contract §4 proxy calls ----

    public async Task<ProxyJsonResponse?> GetAnnotationsAsync(string captureId, double magLimit, CancellationToken ct = default)
    {
        var url = $"/captures/{Uri.EscapeDataString(captureId)}/annotations?mag_limit={magLimit.ToString("0.##", CultureInfo.InvariantCulture)}";
        return await ProxyGetAsync(LongHttp, url, ct);
    }

    public async Task<(int StatusCode, string? Path, string? ErrorBody)> RequestFitsExportAsync(string captureId, CancellationToken ct = default)
    {
        try
        {
            using var resp = await LongHttp.GetAsync($"/captures/{Uri.EscapeDataString(captureId)}/fits", ct);
            var raw = await resp.Content.ReadAsStringAsync(ct);
            if (!resp.IsSuccessStatusCode)
            {
                return ((int)resp.StatusCode, null, raw);
            }

            using var doc = JsonDocument.Parse(raw);
            if (doc.RootElement.TryGetProperty("path", out var p) && p.ValueKind == JsonValueKind.String)
            {
                return ((int)resp.StatusCode, p.GetString(), null);
            }
            return (StatusCodes.Status502BadGateway, null, null);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to request FITS export for capture {CaptureId}", captureId);
            return (StatusCodes.Status503ServiceUnavailable, null, null);
        }
    }

    public async Task<ProxyJsonResponse?> GetTransientsAsync(string idA, string idB, CancellationToken ct = default)
    {
        var url = $"/transients?a={Uri.EscapeDataString(idA)}&b={Uri.EscapeDataString(idB)}";
        return await ProxyGetAsync(LongHttp, url, ct);
    }

    public async Task<ProxyJsonResponse?> TriggerHipsExportAsync(CancellationToken ct = default)
    {
        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(TimeSpan.FromSeconds(15));
            using var resp = await LongHttp.PostAsync("/mosaic/export-hips", null, cts.Token);
            var body = await resp.Content.ReadAsStringAsync(cts.Token);
            var contentType = resp.Content.Headers.ContentType?.ToString() ?? "application/json; charset=utf-8";
            if (resp.IsSuccessStatusCode)
            {
                _versions.UpdateEngineStatus(true, true);
            }
            return new ProxyJsonResponse((int)resp.StatusCode, body, contentType);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to trigger HiPS export on Python engine");
            return null;
        }
    }

    public async Task<ProxyJsonResponse?> GetHipsExportStatusAsync(CancellationToken ct = default)
    {
        return await ProxyGetAsync(FastHttp, "/mosaic/export-hips/status", ct);
    }

    private async Task<ProxyJsonResponse?> ProxyGetAsync(HttpClient client, string relativeUrl, CancellationToken ct)
    {
        try
        {
            using var resp = await client.GetAsync(relativeUrl, ct);
            var body = await resp.Content.ReadAsStringAsync(ct);
            var contentType = resp.Content.Headers.ContentType?.ToString() ?? "application/json; charset=utf-8";
            return new ProxyJsonResponse((int)resp.StatusCode, body, contentType);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to proxy GET {Url} to Python engine", relativeUrl);
            return null;
        }
    }
}
