using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;

namespace AstroObservatory.Services;

/// <summary>LAN URL hints for the admin dashboard, cached for 60 s (interface enumeration is slow on Windows).</summary>
public sealed class NetworkInfoService
{
    private static readonly TimeSpan CacheLifetime = TimeSpan.FromSeconds(60);

    private readonly WebHostInfo _host;
    private readonly object _lock = new();
    private List<string> _cached = new();
    private DateTimeOffset _expiresUtc = DateTimeOffset.MinValue;

    public NetworkInfoService(WebHostInfo host)
    {
        _host = host;
    }

    public List<string> GetLocalLanUrls()
    {
        lock (_lock)
        {
            var now = DateTimeOffset.UtcNow;
            if (now < _expiresUtc) return new List<string>(_cached);
            _cached = Enumerate(_host.Port, _host.Scheme);
            _expiresUtc = now + CacheLifetime;
            return new List<string>(_cached);
        }
    }

    private static List<string> Enumerate(int port, string scheme)
    {
        var urls = new List<string>();
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up ||
                    ni.NetworkInterfaceType == NetworkInterfaceType.Loopback)
                    continue;

                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (IPAddress.IsLoopback(ua.Address))
                        continue;

                    if (ua.Address.AddressFamily == AddressFamily.InterNetwork)
                    {
                        urls.Add($"{scheme}://{ua.Address}:{port}");
                    }
                    else if (ua.Address.AddressFamily == AddressFamily.InterNetworkV6 &&
                             !ua.Address.IsIPv6LinkLocal &&
                             !ua.Address.IsIPv6Multicast &&
                             !ua.Address.IsIPv6Teredo)
                    {
                        var ipText = ua.Address.ToString();
                        var scopeIdx = ipText.IndexOf('%');
                        if (scopeIdx >= 0) ipText = ipText[..scopeIdx];
                        urls.Add($"{scheme}://[{ipText}]:{port}");
                    }
                }
            }
        }
        catch
        {
            // Ignore network enumeration issues
        }
        return urls.Distinct().ToList();
    }
}
