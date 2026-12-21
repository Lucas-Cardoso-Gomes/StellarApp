using AstroObservatory.Data;
using AstroObservatory.Models;
using AstroObservatory.Services;

namespace AstroObservatory.Endpoints;

public static class AuthEndpoints
{
    public static void MapAuthEndpoints(this IEndpointRouteBuilder app)
    {
        var group = app.MapGroup("/api/auth");

        group.MapGet("/status", (HttpContext ctx, AdminAuthService auth) =>
        {
            bool setupRequired = auth.IsSetupRequired;
            return Results.Ok(new
            {
                setupRequired,
                isAdmin = auth.IsAdmin(ctx),
                setupTokenRequired = setupRequired && !AdminAuthService.IsLoopbackRequest(ctx)
            });
        });

        group.MapPost("/setup", async (
            HttpContext ctx,
            AuthPasswordRequestDto req,
            ObservatoryDbContext db,
            AdminAuthService auth) =>
        {
            if (!AdminAuthService.IsPrivateLanOrLoopback(ctx))
            {
                return Results.Json(
                    new { error = "Configuração inicial de senha permitida apenas na máquina local ou na mesma rede local." },
                    statusCode: StatusCodes.Status403Forbidden);
            }

            if (!auth.TryAcquireAuthAttempt(ctx))
            {
                return Results.Json(
                    new { error = "Muitas tentativas. Aguarde alguns minutos." },
                    statusCode: StatusCodes.Status429TooManyRequests);
            }

            if (!auth.IsSetupRequired)
            {
                return Results.Json(
                    new { error = "Administrador já configurado." },
                    statusCode: StatusCodes.Status403Forbidden);
            }

            bool isLoopback = AdminAuthService.IsLoopbackRequest(ctx);
            if (!isLoopback && !auth.VerifySetupToken(req.SetupToken))
            {
                return Results.Json(
                    new { error = "Token de configuração inicial obrigatório ou inválido. Consulte o console do servidor ou data/setup_token.txt." },
                    statusCode: StatusCodes.Status403Forbidden);
            }

            var password = req.Password ?? string.Empty;
            if (password.Length < AdminAuthService.MinNewPasswordLength)
            {
                return Results.BadRequest(new
                {
                    error = $"A senha deve ter pelo menos {AdminAuthService.MinNewPasswordLength} caracteres."
                });
            }

            var created = await auth.TrySetupPasswordAsync(db, password);
            if (!created)
            {
                return Results.Json(
                    new { error = "Administrador já configurado." },
                    statusCode: StatusCodes.Status403Forbidden);
            }

            auth.ClearFailedAttempts(ctx);
            await auth.CreateSessionAsync(ctx, db);
            return Results.Ok(new { setupRequired = false, isAdmin = true });
        });

        group.MapPost("/login", async (
            HttpContext ctx,
            AuthPasswordRequestDto req,
            ObservatoryDbContext db,
            AdminAuthService auth) =>
        {
            if (!auth.TryAcquireAuthAttempt(ctx))
            {
                return Results.Json(
                    new { error = "Muitas tentativas. Aguarde alguns minutos." },
                    statusCode: StatusCodes.Status429TooManyRequests);
            }

            if (auth.IsSetupRequired)
            {
                return Results.BadRequest(new { error = "Configuração inicial necessária." });
            }

            if (!await auth.VerifyCurrentPasswordAsync(db, req.Password))
            {
                return Results.Json(
                    new { error = "Senha incorreta." },
                    statusCode: StatusCodes.Status401Unauthorized);
            }

            auth.ClearFailedAttempts(ctx);
            await auth.CreateSessionAsync(ctx, db);
            return Results.Ok(new { setupRequired = false, isAdmin = true });
        });

        group.MapPost("/logout", async (
            HttpContext ctx,
            ObservatoryDbContext db,
            AdminAuthService auth) =>
        {
            await auth.RevokeCurrentSessionAsync(ctx, db);
            return Results.Ok(new { setupRequired = auth.IsSetupRequired, isAdmin = false });
        });

        group.MapPost("/change-password", async (
            HttpContext ctx,
            ChangePasswordRequestDto req,
            ObservatoryDbContext db,
            AdminAuthService auth) =>
        {
            if (!auth.TryAcquireAuthAttempt(ctx))
            {
                return Results.Json(
                    new { error = "Muitas tentativas. Aguarde alguns minutos." },
                    statusCode: StatusCodes.Status429TooManyRequests);
            }

            if (!await auth.VerifyCurrentPasswordAsync(db, req.CurrentPassword))
            {
                return Results.Json(
                    new { error = "Senha atual incorreta." },
                    statusCode: StatusCodes.Status401Unauthorized);
            }

            var newPassword = req.NewPassword ?? string.Empty;
            if (newPassword.Length < AdminAuthService.MinNewPasswordLength)
            {
                return Results.BadRequest(new
                {
                    error = $"A nova senha deve ter pelo menos {AdminAuthService.MinNewPasswordLength} caracteres."
                });
            }

            await auth.UpdatePasswordAndRotateSessionsAsync(db, ctx, newPassword);
            auth.ClearFailedAttempts(ctx);
            return Results.Ok(new { ok = true });
        }).RequireAdmin();
    }
}
