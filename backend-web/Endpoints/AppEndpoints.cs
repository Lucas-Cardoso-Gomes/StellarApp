using AstroObservatory.Services;

namespace AstroObservatory.Endpoints;

public static class AppEndpoints
{
    public static void MapAppEndpoints(this IEndpointRouteBuilder app)
    {
        var group = app.MapGroup("/api/app");

        // Public metadata about the hosted Android APK (AstroStacker)
        group.MapGet("/android", (ApkDistributionService apkService, HttpResponse response) =>
        {
            response.Headers.CacheControl = "no-store";
            var info = apkService.GetActiveApk();
            if (info is null)
            {
                return Results.Ok(new
                {
                    available = false,
                    downloadUrl = "/api/app/android/download",
                    shortDownloadUrl = "/download/apk"
                });
            }

            return Results.Ok(FormatInfo(info));
        });

        // Public APK binary download (direct & short link for mobile browsers)
        group.MapGet("/android/download", ServeApkDownload);
        app.MapGet("/download/apk", ServeApkDownload);

        // Admin-only APK upload so a freshly built APK can be published directly from the web UI
        group.MapPost("/android/upload", async (
            HttpRequest request,
            ApkDistributionService apkService,
            CancellationToken ct) =>
        {
            if (!request.HasFormContentType)
                return Results.BadRequest(new { error = "Esperado multipart/form-data com o arquivo .apk." });

            var form = await request.ReadFormAsync(ct);
            var file = form.Files.GetFile("apk") ?? form.Files.FirstOrDefault();
            if (file is null)
                return Results.BadRequest(new { error = "Selecione um arquivo .apk para enviar." });

            var (info, error) = await apkService.SaveUploadedApkAsync(file, ct);
            if (error is not null || info is null)
                return Results.BadRequest(new { error = error ?? "Falha ao processar APK." });

            return Results.Ok(FormatInfo(info));
        })
        .RequireAdmin()
        .WithMaxBodySize(ApkDistributionService.MaxApkBytes);

        // Admin-only removal of uploaded APK(s) from data/apk/
        group.MapDelete("/android", (ApkDistributionService apkService) =>
        {
            int removed = apkService.DeleteManagedApks();
            var remaining = apkService.GetActiveApk();
            return Results.Ok(new
            {
                removed,
                active = remaining is not null ? FormatInfo(remaining) : new { available = false }
            });
        })
        .RequireAdmin();
    }

    private static IResult ServeApkDownload(ApkDistributionService apkService, HttpResponse response)
    {
        var info = apkService.GetActiveApk();
        if (info is null || !File.Exists(info.FullPath))
        {
            return Results.Json(
                new { error = "Nenhum APK do AstroStacker está disponível no servidor no momento." },
                statusCode: StatusCodes.Status404NotFound);
        }

        response.Headers.CacheControl = "no-store";
        response.Headers["X-Content-Type-Options"] = "nosniff";
        return Results.File(
            path: info.FullPath,
            contentType: ApkDistributionService.ApkContentType,
            fileDownloadName: info.FileName,
            lastModified: new DateTimeOffset(info.UpdatedUtc, TimeSpan.Zero),
            enableRangeProcessing: true);
    }

    private static object FormatInfo(ApkArtifactInfo info) => new
    {
        available = true,
        fileName = info.FileName,
        versionHint = info.VersionHint,
        sizeBytes = info.SizeBytes,
        sha256 = info.Sha256,
        updatedUtc = info.UpdatedUtc,
        source = info.Source,
        downloadUrl = "/api/app/android/download",
        shortDownloadUrl = "/download/apk"
    };
}
