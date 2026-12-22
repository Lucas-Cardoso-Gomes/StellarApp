using AstroObservatory.Services;

namespace AstroObservatory.Endpoints;

public sealed record MaxBodySizeMetadata(long Bytes);

public sealed class RequireAdminFilter : IEndpointFilter
{
    public ValueTask<object?> InvokeAsync(EndpointFilterInvocationContext context, EndpointFilterDelegate next)
    {
        var auth = context.HttpContext.RequestServices.GetRequiredService<AdminAuthService>();
        if (!auth.IsAdmin(context.HttpContext))
        {
            return ValueTask.FromResult<object?>(
                Results.Json(new { error = "Acesso restrito ao administrador." }, statusCode: StatusCodes.Status401Unauthorized));
        }

        return next(context);
    }
}

public sealed class RequireLoopbackFilter : IEndpointFilter
{
    public ValueTask<object?> InvokeAsync(EndpointFilterInvocationContext context, EndpointFilterDelegate next)
    {
        if (!AdminAuthService.IsLoopbackRequest(context.HttpContext))
        {
            return ValueTask.FromResult<object?>(
                Results.Json(new { error = "Acesso restrito ao loopback local." }, statusCode: StatusCodes.Status403Forbidden));
        }

        return next(context);
    }
}

public sealed class RequireInternalTokenFilter : IEndpointFilter
{
    public ValueTask<object?> InvokeAsync(EndpointFilterInvocationContext context, EndpointFilterDelegate next)
    {
        var tokenService = context.HttpContext.RequestServices.GetRequiredService<InternalTokenService>();
        if (!tokenService.IsValidRequest(context.HttpContext))
        {
            return ValueTask.FromResult<object?>(
                Results.Json(new { error = "Token interno ausente ou inválido." }, statusCode: StatusCodes.Status401Unauthorized));
        }

        return next(context);
    }
}

public static class EndpointFilterExtensions
{
    public static RouteHandlerBuilder RequireAdmin(this RouteHandlerBuilder builder) =>
        builder.AddEndpointFilter<RequireAdminFilter>();

    public static RouteGroupBuilder RequireAdmin(this RouteGroupBuilder builder) =>
        builder.AddEndpointFilter<RequireAdminFilter>();

    public static RouteHandlerBuilder RequireLoopback(this RouteHandlerBuilder builder) =>
        builder.AddEndpointFilter<RequireLoopbackFilter>();

    public static RouteGroupBuilder RequireLoopback(this RouteGroupBuilder builder) =>
        builder.AddEndpointFilter<RequireLoopbackFilter>();

    public static RouteHandlerBuilder RequireInternalToken(this RouteHandlerBuilder builder) =>
        builder.AddEndpointFilter<RequireInternalTokenFilter>();

    public static RouteGroupBuilder RequireInternalToken(this RouteGroupBuilder builder) =>
        builder.AddEndpointFilter<RequireInternalTokenFilter>();

    public static RouteHandlerBuilder WithMaxBodySize(this RouteHandlerBuilder builder, long maxBytes) =>
        builder.WithMetadata(new MaxBodySizeMetadata(maxBytes));
}
