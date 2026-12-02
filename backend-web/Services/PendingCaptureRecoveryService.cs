using AstroObservatory.Data;
using Microsoft.EntityFrameworkCore;

namespace AstroObservatory.Services;

public class PendingCaptureRecoveryService : BackgroundService
{
    private readonly IServiceScopeFactory _scopeFactory;
    private readonly ILogger<PendingCaptureRecoveryService> _logger;

    public PendingCaptureRecoveryService(
        IServiceScopeFactory scopeFactory,
        ILogger<PendingCaptureRecoveryService> logger)
    {
        _scopeFactory = scopeFactory;
        _logger = logger;
    }

    protected override async Task ExecuteAsync(CancellationToken stoppingToken)
    {
        try
        {
            await Task.Delay(TimeSpan.FromSeconds(2), stoppingToken);
        }
        catch (OperationCanceledException)
        {
            return;
        }

        while (!stoppingToken.IsCancellationRequested)
        {
            try
            {
                using var scope = _scopeFactory.CreateScope();
                var db = scope.ServiceProvider.GetRequiredService<ObservatoryDbContext>();
                var hasUnfinished = await db.Captures.AnyAsync(
                    c => c.Status == "PENDING"
                      || c.Status == "SOLVING_WCS"
                      || c.Status == "BLENDING_MOSAIC"
                      || c.Status == "GENERATING_TILES",
                    stoppingToken);

                if (hasUnfinished)
                {
                    var pyClient = scope.ServiceProvider.GetRequiredService<PythonEngineClient>();
                    var (online, busy, _, _) = await pyClient.GetEngineStatusAsync(stoppingToken);
                    if (online && !busy)
                    {
                        var ok = await pyClient.ProcessPendingCapturesAsync(stoppingToken);
                        if (ok)
                        {
                            _logger.LogInformation("Triggered Python engine to resume unfinished captures.");
                        }
                    }
                }
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (Exception ex)
            {
                _logger.LogWarning(ex, "PendingCaptureRecoveryService check failed");
            }

            try
            {
                await Task.Delay(TimeSpan.FromSeconds(8), stoppingToken);
            }
            catch (OperationCanceledException)
            {
                break;
            }
        }
    }
}
