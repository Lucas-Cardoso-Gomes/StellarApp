using System.Net.Http.Json;
using System.Text.Json;
using AstroObservatory.Models;

namespace AstroObservatory.Services;

public class PythonEngineClient
{
    public const string ExpectedServiceId = "astro-observatory-engine";

    private readonly HttpClient _http;
    private readonly ILogger<PythonEngineClient> _logger;

    public PythonEngineClient(HttpClient http, ILogger<PythonEngineClient> logger)
    {
        _http = http;
        _logger = logger;
    }

    public string BaseUrl => _http.BaseAddress?.ToString().TrimEnd('/') ?? "http://127.0.0.1:8011";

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

    public async Task<bool> IsHealthyAsync(CancellationToken ct = default)
    {
        var (online, _, _, _) = await GetEngineStatusAsync(ct);
        return online;
    }

    public async Task<(bool Online, bool Busy, string? ActiveJob, int QueueSize)> GetEngineStatusAsync(CancellationToken ct = default)
    {
        var (online, busy, activeJob, queueSize, _, _) = await GetEngineStatusWithHardwareAsync(ct);
        return (online, busy, activeJob, queueSize);
    }

    public async Task<(bool Online, bool Busy, string? ActiveJob, int QueueSize, HardwareStatusDto? Hardware, ReprocessStatusDto? ReprocessStatus)> GetEngineStatusWithHardwareAsync(CancellationToken ct = default)
    {
        try
        {
            using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeoutCts.CancelAfter(TimeSpan.FromSeconds(10));
            using var resp = await _http.GetAsync("/health", timeoutCts.Token);
            if (!resp.IsSuccessStatusCode) return (false, false, null, 0, null, null);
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
            return (true, !string.IsNullOrEmpty(activeJob) || queueSize > 0, activeJob, queueSize, hw, rep);
        }
        catch
        {
            return (false, false, null, 0, null, null);
        }
    }

    public async Task<HardwareStatusDto?> GetHardwareStatusAsync(CancellationToken ct = default)
    {
        try
        {
            using var resp = await _http.GetAsync("/hardware/status", ct);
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
            using var resp = await _http.PutAsJsonAsync("/hardware/mode", new { mode }, ct);
            if (!resp.IsSuccessStatusCode) return null;
            var raw = await resp.Content.ReadAsStringAsync(ct);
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
            using var resp = await _http.GetAsync("/captures/pixel-hashes", ct);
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

    public async Task<(bool Ok, int StatusCode, string? Error, JsonElement? Data)> UnifyMosaicAsync(
        bool replaceOriginals,
        string? unifiedCaptureId,
        CancellationToken ct = default)
    {
        try
        {
            using var resp = await _http.PostAsJsonAsync(
                "/mosaic/unify",
                new
                {
                    replace_originals = replaceOriginals,
                    unified_capture_id = unifiedCaptureId
                },
                ct);
            var raw = await resp.Content.ReadAsStringAsync(ct);
            if (!resp.IsSuccessStatusCode)
            {
                string? detail = null;
                try
                {
                    using var errDoc = JsonDocument.Parse(raw);
                    if (errDoc.RootElement.TryGetProperty("detail", out var dp))
                        detail = dp.GetString();
                }
                catch { }
                return (false, (int)resp.StatusCode, detail ?? $"Erro HTTP {(int)resp.StatusCode}", null);
            }
            var data = JsonSerializer.Deserialize<JsonElement>(raw);
            return (true, (int)resp.StatusCode, null, data);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to unify mosaic on Python engine");
            return (false, 503, "Motor científico Python offline ou indisponível.", null);
        }
    }

    public async Task<JsonElement?> GetOverlapsAsync(CancellationToken ct = default)
    {
        try
        {
            using var resp = await _http.GetAsync("/captures/overlaps", ct);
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
        var (ok, _, _, _, _) = await TriggerMosaicReprocessDetailedAsync(ct);
        return ok;
    }

    public async Task<(bool Ok, int JobId, int QueueSize, int RecoveredPending, ReprocessStatusDto? ReprocessStatus)> TriggerMosaicReprocessDetailedAsync(CancellationToken ct = default)
    {
        try
        {
            using var resp = await _http.PostAsync("/mosaic/reprocess", null, ct);
            if (!resp.IsSuccessStatusCode) return (false, 0, 0, 0, null);
            var raw = await resp.Content.ReadAsStringAsync(ct);
            using var doc = JsonDocument.Parse(raw);
            var root = doc.RootElement;
            int jobId = root.TryGetProperty("job_id", out var jp) && jp.TryGetInt32(out var jv) ? jv : 0;
            int queueSize = root.TryGetProperty("queue_size", out var qp) && qp.TryGetInt32(out var qv) ? qv : 0;
            int recovered = root.TryGetProperty("recovered_pending", out var rp) && rp.TryGetInt32(out var rv) ? rv : 0;
            ReprocessStatusDto? rep = root.TryGetProperty("reprocess_status", out var rsp)
                ? ParseReprocessStatus(rsp)
                : null;
            return (true, jobId, queueSize, recovered, rep);
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to trigger mosaic reprocess on Python engine");
            return (false, 0, 0, 0, null);
        }
    }

    public async Task<bool> RetryFailedCapturesAsync(CancellationToken ct = default)
    {
        try
        {
            using var resp = await _http.PostAsync("/captures/retry-failed", null, ct);
            return resp.IsSuccessStatusCode;
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to trigger retry-failed on Python engine");
            return false;
        }
    }

    public async Task<bool> ProcessPendingCapturesAsync(CancellationToken ct = default)
    {
        try
        {
            using var resp = await _http.PostAsync("/captures/process-pending", null, ct);
            return resp.IsSuccessStatusCode;
        }
        catch (Exception ex)
        {
            _logger.LogWarning(ex, "Failed to trigger process-pending on Python engine");
            return false;
        }
    }
}
