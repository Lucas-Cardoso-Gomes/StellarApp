using System.Buffers;
using System.Net;
using System.Net.Sockets;
using System.Text;
using Microsoft.AspNetCore.Connections;

namespace AstroObservatory.Services;

/// <summary>
/// Kestrel connection middleware placed before TLS/HTTPS termination.
/// Peeks the first byte of incoming TCP connections on an HTTPS port:
/// - TLS handshakes (0x16) are forwarded untouched to the HTTPS middleware.
/// - Plain-text HTTP requests receive an HTTP 307 Temporary Redirect to https://...
///   instead of abruptly closing the socket (which browsers display as ERR_EMPTY_RESPONSE).
/// </summary>
public static class HttpToHttpsRedirectConnectionMiddleware
{
    private const byte TlsHandshakeRecordType = 0x16;
    private const int MaxHeaderBytes = 16 * 1024;
    private static readonly TimeSpan ReadTimeout = TimeSpan.FromSeconds(5);

    public static ConnectionDelegate Wrap(ConnectionDelegate next)
    {
        return connection => HandleConnectionAsync(connection, next);
    }

    private static async Task HandleConnectionAsync(ConnectionContext connection, ConnectionDelegate next)
    {
        var input = connection.Transport.Input;

        using var initialCts = CancellationTokenSource.CreateLinkedTokenSource(connection.ConnectionClosed);
        initialCts.CancelAfter(ReadTimeout);

        ReadOnlySequence<byte> buffer;
        try
        {
            while (true)
            {
                var result = await input.ReadAsync(initialCts.Token);
                buffer = result.Buffer;

                if (!buffer.IsEmpty)
                {
                    break;
                }

                if (result.IsCompleted || result.IsCanceled)
                {
                    input.AdvanceTo(buffer.End);
                    return;
                }

                input.AdvanceTo(buffer.Start, buffer.End);
            }
        }
        catch (OperationCanceledException)
        {
            return;
        }

        byte firstByte = buffer.FirstSpan[0];

        // TLS ClientHello (record type 0x16) or non-ASCII binary traffic:
        // leave buffered bytes untouched and hand off to Kestrel's TLS middleware.
        if (firstByte == TlsHandshakeRecordType || !IsAsciiUppercaseLetter(firstByte))
        {
            initialCts.Dispose();
            input.AdvanceTo(buffer.Start);
            await next(connection);
            return;
        }

        // Plain-text HTTP request on the HTTPS port: read request headers up to CRLFCRLF.
        string headerText;
        try
        {
            headerText = await ReadHttpHeaderBlockAsync(input, buffer, initialCts.Token);
        }
        catch (OperationCanceledException)
        {
            return;
        }

        var (method, target, hostHeader) = ParseRequestHead(headerText);
        var host = ResolveRedirectHost(hostHeader, connection.LocalEndPoint);
        var location = $"https://{host}{target}";

        var isHead = string.Equals(method, "HEAD", StringComparison.OrdinalIgnoreCase);
        var bodyBytes = isHead
            ? Array.Empty<byte>()
            : Encoding.UTF8.GetBytes($"Redirecting to {location}\r\n");

        var responseHeader =
            "HTTP/1.1 307 Temporary Redirect\r\n" +
            $"Location: {location}\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            $"Content-Length: {bodyBytes.Length}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n" +
            "\r\n";

        var headerBytes = Encoding.ASCII.GetBytes(responseHeader);
        var output = connection.Transport.Output;

        try
        {
            await output.WriteAsync(headerBytes, connection.ConnectionClosed);
            if (bodyBytes.Length > 0)
            {
                await output.WriteAsync(bodyBytes, connection.ConnectionClosed);
            }
            await output.FlushAsync(connection.ConnectionClosed);
        }
        catch (OperationCanceledException)
        {
            // Client closed connection before receiving redirect.
        }
    }

    private static async Task<string> ReadHttpHeaderBlockAsync(
        System.IO.Pipelines.PipeReader input,
        ReadOnlySequence<byte> currentBuffer,
        CancellationToken ct)
    {
        var buffer = currentBuffer;

        while (true)
        {
            if (TryFindHeaderTerminator(buffer, out var headerEnd))
            {
                var slice = buffer.Slice(0, headerEnd);
                var text = DecodeAscii(slice);
                input.AdvanceTo(buffer.End);
                return text;
            }

            if (buffer.Length >= MaxHeaderBytes)
            {
                var slice = buffer.Slice(0, MaxHeaderBytes);
                var text = DecodeAscii(slice);
                input.AdvanceTo(buffer.End);
                return text;
            }

            input.AdvanceTo(buffer.Start, buffer.End);
            var result = await input.ReadAsync(ct);
            buffer = result.Buffer;

            if (result.IsCompleted || result.IsCanceled)
            {
                var text = DecodeAscii(buffer);
                input.AdvanceTo(buffer.End);
                return text;
            }
        }
    }

    private static bool TryFindHeaderTerminator(in ReadOnlySequence<byte> buffer, out SequencePosition endPosition)
    {
        var reader = new SequenceReader<byte>(buffer);
        while (reader.TryReadTo(out ReadOnlySequence<byte> _, (byte)'\n'))
        {
            if (reader.TryPeek(out byte next))
            {
                if (next == (byte)'\n')
                {
                    endPosition = reader.Position;
                    return true;
                }
                if (next == (byte)'\r' && reader.Remaining >= 2)
                {
                    var lookahead = reader;
                    lookahead.Advance(1);
                    if (lookahead.TryPeek(out byte afterCr) && afterCr == (byte)'\n')
                    {
                        endPosition = reader.Position;
                        return true;
                    }
                }
            }
        }

        endPosition = default;
        return false;
    }

    private static string DecodeAscii(in ReadOnlySequence<byte> sequence)
    {
        if (sequence.IsEmpty)
        {
            return string.Empty;
        }

        if (sequence.IsSingleSegment)
        {
            return Encoding.ASCII.GetString(sequence.FirstSpan);
        }

        return Encoding.ASCII.GetString(sequence.ToArray());
    }

    private static (string Method, string Target, string? Host) ParseRequestHead(string headerText)
    {
        string method = "GET";
        string target = "/";
        string? host = null;

        var lines = headerText.Split('\n');
        if (lines.Length > 0)
        {
            var requestLine = lines[0].Trim('\r', ' ');
            var parts = requestLine.Split(' ', 3, StringSplitOptions.RemoveEmptyEntries);
            if (parts.Length >= 1)
            {
                method = parts[0];
            }
            if (parts.Length >= 2)
            {
                target = SanitizeTarget(parts[1]);
            }
        }

        for (int i = 1; i < lines.Length; i++)
        {
            var line = lines[i].TrimEnd('\r');
            if (line.Length == 0)
            {
                break;
            }

            if (line.StartsWith("Host:", StringComparison.OrdinalIgnoreCase))
            {
                host = line.Substring(5).Trim();
                break;
            }
        }

        return (method, target, host);
    }

    private static string SanitizeTarget(string rawTarget)
    {
        if (string.IsNullOrWhiteSpace(rawTarget) || rawTarget == "*")
        {
            return "/";
        }

        string candidate = rawTarget;
        if (candidate.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ||
            candidate.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
        {
            if (Uri.TryCreate(candidate, UriKind.Absolute, out var absoluteUri))
            {
                candidate = absoluteUri.PathAndQuery;
            }
            else
            {
                return "/";
            }
        }

        if (!candidate.StartsWith('/'))
        {
            return "/";
        }

        foreach (char c in candidate)
        {
            if (c < 0x20 || c == 0x7F || char.IsWhiteSpace(c))
            {
                return "/";
            }
        }

        return candidate;
    }

    private static string ResolveRedirectHost(string? hostHeader, EndPoint? localEndPoint)
    {
        int localPort = (localEndPoint as IPEndPoint)?.Port ?? 5000;

        if (IsValidHostHeader(hostHeader))
        {
            var trimmed = hostHeader!;
            if (!HostHasPort(trimmed) && localPort is > 0 and not 443)
            {
                return $"{trimmed}:{localPort}";
            }
            return trimmed;
        }

        if (localEndPoint is IPEndPoint ipEp)
        {
            var addr = ipEp.Address;
            if (addr.IsIPv4MappedToIPv6)
            {
                addr = addr.MapToIPv4();
            }

            if (IPAddress.Any.Equals(addr) || IPAddress.IPv6Any.Equals(addr))
            {
                return localPort == 443 ? "localhost" : $"localhost:{localPort}";
            }

            string hostPart = addr.AddressFamily == AddressFamily.InterNetworkV6
                ? $"[{addr}]"
                : addr.ToString();
            return localPort == 443 ? hostPart : $"{hostPart}:{localPort}";
        }

        return localPort == 443 ? "localhost" : $"localhost:{localPort}";
    }

    private static bool IsValidHostHeader(string? host)
    {
        if (string.IsNullOrWhiteSpace(host) || host.Length > 255)
        {
            return false;
        }

        foreach (char c in host)
        {
            if (c <= 0x20 || c >= 0x7F || c is '/' or '\\' or '?' or '#' or '@')
            {
                return false;
            }
        }

        return true;
    }

    private static bool HostHasPort(string host)
    {
        if (host.StartsWith('['))
        {
            int closeIdx = host.IndexOf(']');
            return closeIdx > 0 && closeIdx + 1 < host.Length && host[closeIdx + 1] == ':';
        }

        int colonIdx = host.LastIndexOf(':');
        return colonIdx > 0 && colonIdx + 1 < host.Length;
    }

    private static bool IsAsciiUppercaseLetter(byte b) => b is >= (byte)'A' and <= (byte)'Z';

    /// <summary>
    /// Extracts the set of ports configured with the https:// scheme from --urls,
    /// ASPNETCORE_URLS, or the default port when HTTPS is enabled.
    /// </summary>
    public static HashSet<int> ResolveHttpsPorts(string[] args, int defaultWebPort, bool httpsEnabled)
    {
        var ports = new HashSet<int>();
        string? rawUrls = null;

        for (int i = 0; i < args.Length; i++)
        {
            var arg = args[i];
            if (arg.Equals("--urls", StringComparison.OrdinalIgnoreCase) && i + 1 < args.Length)
            {
                rawUrls = args[i + 1];
            }
            else if (arg.StartsWith("--urls=", StringComparison.OrdinalIgnoreCase))
            {
                rawUrls = arg.Substring("--urls=".Length);
            }
        }

        if (string.IsNullOrWhiteSpace(rawUrls))
        {
            rawUrls = Environment.GetEnvironmentVariable("ASPNETCORE_URLS");
        }

        if (string.IsNullOrWhiteSpace(rawUrls))
        {
            if (httpsEnabled)
            {
                ports.Add(defaultWebPort);
            }
            return ports;
        }

        foreach (var entry in rawUrls.Split(';', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
        {
            if (!entry.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }

            // Replace Kestrel wildcard hosts (* or +) with a valid hostname for Uri parsing.
            var normalized = entry
                .Replace("://*:", "://localhost:", StringComparison.Ordinal)
                .Replace("://+:", "://localhost:", StringComparison.Ordinal);

            if (normalized.Equals("https://*", StringComparison.OrdinalIgnoreCase) ||
                normalized.Equals("https://+", StringComparison.OrdinalIgnoreCase))
            {
                ports.Add(443);
                continue;
            }

            if (Uri.TryCreate(normalized, UriKind.Absolute, out var uri) && uri.Port is > 0 and <= 65535)
            {
                ports.Add(uri.Port);
            }
        }

        return ports;
    }
}
