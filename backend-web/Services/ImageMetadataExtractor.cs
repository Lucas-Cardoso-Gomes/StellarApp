using System.Buffers.Binary;
using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;

namespace AstroObservatory.Services;

public sealed record ImageMetadataResult(
    double? ExposureSec,
    string? ExposureSource,
    int? Iso,
    string? DeviceModel);

/// <summary>
/// Zero-dependency, offline-friendly image metadata extractor for JPEG, TIFF, PNG, and WebP.
/// Reads EXIF (ExposureTime 0x829A, ShutterSpeedValue 0x9201, ISO 0x8827/0x8833, Make/Model)
/// and XMP / text metadata chunks to determine exposure time without relying on hardcoded defaults.
/// </summary>
public static partial class ImageMetadataExtractor
{
    private const double MinValidExposureSec = 1e-6;
    private const double MaxValidExposureSec = 86400.0 * 30.0; // 30 days upper sanity bound

    public static ImageMetadataResult ExtractFromFile(string filePath)
    {
        if (string.IsNullOrWhiteSpace(filePath) || !File.Exists(filePath))
            return new ImageMetadataResult(null, null, null, null);

        try
        {
            using var fs = new FileStream(filePath, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
            if (fs.Length < 12)
                return new ImageMetadataResult(null, null, null, null);

            Span<byte> sig = stackalloc byte[12];
            int read = fs.Read(sig);
            if (read < 12)
                return new ImageMetadataResult(null, null, null, null);

            fs.Position = 0;

            // JPEG: FF D8
            if (sig[0] == 0xFF && sig[1] == 0xD8)
                return ParseJpeg(fs);

            // TIFF: II 2A 00 or MM 00 2A
            if ((sig[0] == (byte)'I' && sig[1] == (byte)'I' && sig[2] == 0x2A && sig[3] == 0x00) ||
                (sig[0] == (byte)'M' && sig[1] == (byte)'M' && sig[2] == 0x00 && sig[3] == 0x2A))
                return ParseTiffStream(fs);

            // PNG: 89 50 4E 47 0D 0A 1A 0A
            if (sig[0] == 0x89 && sig[1] == 0x50 && sig[2] == 0x4E && sig[3] == 0x47 &&
                sig[4] == 0x0D && sig[5] == 0x0A && sig[6] == 0x1A && sig[7] == 0x0A)
                return ParsePng(fs);

            // WebP: RIFF .... WEBP
            if (sig[0] == (byte)'R' && sig[1] == (byte)'I' && sig[2] == (byte)'F' && sig[3] == (byte)'F' &&
                sig[8] == (byte)'W' && sig[9] == (byte)'E' && sig[10] == (byte)'B' && sig[11] == (byte)'P')
                return ParseWebP(fs);

            return new ImageMetadataResult(null, null, null, null);
        }
        catch
        {
            return new ImageMetadataResult(null, null, null, null);
        }
    }

    private sealed class MutableMeta
    {
        public double? ExposureSec;
        public string? ExposureSource;
        public double? ShutterSpeedApex;
        public int? Iso;
        public string? Make;
        public string? Model;
        public string? XmpText;
        public readonly List<string> ExtraText = new();

        public ImageMetadataResult Build()
        {
            double? exp = ExposureSec;
            string? src = ExposureSource;

            if (!IsValidExposure(exp) && ShutterSpeedApex.HasValue && double.IsFinite(ShutterSpeedApex.Value))
            {
                double fromApex = Math.Pow(2.0, -ShutterSpeedApex.Value);
                if (IsValidExposure(fromApex))
                {
                    exp = fromApex;
                    src = "EXIF";
                }
            }

            if (!IsValidExposure(exp) && !string.IsNullOrWhiteSpace(XmpText))
            {
                var xmpExp = TryParseExposureFromXmp(XmpText!);
                if (IsValidExposure(xmpExp))
                {
                    exp = xmpExp;
                    src = "XMP";
                }
            }

            if (!Iso.HasValue && !string.IsNullOrWhiteSpace(XmpText))
            {
                Iso = TryParseIsoFromXmp(XmpText!);
            }

            if (!IsValidExposure(exp))
            {
                foreach (var txt in ExtraText)
                {
                    var textExp = TryParseExposureFromText(txt);
                    if (IsValidExposure(textExp))
                    {
                        exp = textExp;
                        src = "METADATA";
                        break;
                    }
                }
            }

            if (IsValidExposure(exp))
            {
                exp = Math.Round(exp!.Value, 6);
            }
            else
            {
                exp = null;
                src = null;
            }

            string? device = FormatDeviceModel(Make, Model);
            return new ImageMetadataResult(exp, src, Iso, device);
        }
    }

    private static bool IsValidExposure(double? sec) =>
        sec.HasValue && double.IsFinite(sec.Value) && sec.Value >= MinValidExposureSec && sec.Value <= MaxValidExposureSec;

    private static string? FormatDeviceModel(string? make, string? model)
    {
        var mk = make?.Trim();
        var md = model?.Trim();
        if (string.IsNullOrWhiteSpace(mk) && string.IsNullOrWhiteSpace(md)) return null;
        if (string.IsNullOrWhiteSpace(mk)) return md;
        if (string.IsNullOrWhiteSpace(md)) return mk;
        if (md.StartsWith(mk, StringComparison.OrdinalIgnoreCase)) return md;
        return $"{mk} {md}";
    }

    // --- JPEG ---
    private static ImageMetadataResult ParseJpeg(Stream s)
    {
        var meta = new MutableMeta();
        s.Position = 2; // skip FF D8

        Span<byte> hdr = stackalloc byte[4];
        while (s.Position + 2 <= s.Length)
        {
            int b = s.ReadByte();
            if (b < 0) break;
            if (b != 0xFF) continue;

            int marker;
            do
            {
                marker = s.ReadByte();
            } while (marker == 0xFF);

            if (marker < 0 || marker == 0xD9 || marker == 0xDA) // EOI or SOS (start of image scan)
                break;

            // Standalone markers without length
            if (marker is >= 0xD0 and <= 0xD7 or 0x01)
                continue;

            int hi = s.ReadByte();
            int lo = s.ReadByte();
            if (hi < 0 || lo < 0) break;
            int segLen = (hi << 8) | lo;
            if (segLen < 2) break;
            int payloadLen = segLen - 2;
            long nextPos = s.Position + payloadLen;
            if (nextPos > s.Length) break;

            if (marker == 0xE1 && payloadLen > 6 && payloadLen <= 2 * 1024 * 1024) // APP1
            {
                var buf = new byte[payloadLen];
                if (ReadExact(s, buf))
                {
                    // EXIF: "Exif\0\0"
                    if (payloadLen > 14 &&
                        buf[0] == (byte)'E' && buf[1] == (byte)'x' && buf[2] == (byte)'i' &&
                        buf[3] == (byte)'f' && buf[4] == 0 && buf[5] == 0)
                    {
                        using var ms = new MemoryStream(buf, 6, payloadLen - 6, writable: false);
                        ParseTiffInto(ms, meta);
                    }
                    else
                    {
                        // XMP: "http://ns.adobe.com/xap/1.0/\0"
                        const string xmpPrefix = "http://ns.adobe.com/xap/1.0/\0";
                        if (payloadLen > xmpPrefix.Length &&
                            Encoding.ASCII.GetString(buf, 0, xmpPrefix.Length) == xmpPrefix)
                        {
                            meta.XmpText = Encoding.UTF8.GetString(buf, xmpPrefix.Length, payloadLen - xmpPrefix.Length);
                        }
                    }
                }
            }
            else if (marker == 0xFE && payloadLen > 0 && payloadLen <= 65536) // COM
            {
                var buf = new byte[payloadLen];
                if (ReadExact(s, buf))
                    meta.ExtraText.Add(Encoding.UTF8.GetString(buf));
            }

            s.Position = nextPos;
        }

        return meta.Build();
    }

    // --- TIFF ---
    private static ImageMetadataResult ParseTiffStream(Stream s)
    {
        var meta = new MutableMeta();
        ParseTiffInto(s, meta);
        return meta.Build();
    }

    // --- PNG ---
    private static ImageMetadataResult ParsePng(Stream s)
    {
        var meta = new MutableMeta();
        s.Position = 8; // skip PNG signature

        Span<byte> chunkHdr = stackalloc byte[8];
        while (s.Position + 8 <= s.Length)
        {
            if (s.Read(chunkHdr) != 8) break;
            uint length = BinaryPrimitives.ReadUInt32BigEndian(chunkHdr.Slice(0, 4));
            string type = Encoding.ASCII.GetString(chunkHdr.Slice(4, 4));
            long dataStart = s.Position;
            long nextPos = dataStart + length + 4; // +4 CRC
            if (nextPos > s.Length) break;

            if (type == "eXIf" && length >= 8 && length <= 2 * 1024 * 1024)
            {
                var buf = new byte[length];
                if (ReadExact(s, buf))
                {
                    int offset = 0;
                    if (buf.Length > 6 && buf[0] == (byte)'E' && buf[1] == (byte)'x' &&
                        buf[2] == (byte)'i' && buf[3] == (byte)'f' && buf[4] == 0 && buf[5] == 0)
                        offset = 6;
                    using var ms = new MemoryStream(buf, offset, buf.Length - offset, writable: false);
                    ParseTiffInto(ms, meta);
                }
            }
            else if ((type == "tEXt" || type == "iTXt") && length > 0 && length <= 2 * 1024 * 1024)
            {
                var buf = new byte[length];
                if (ReadExact(s, buf))
                {
                    var txt = Encoding.UTF8.GetString(buf);
                    if (txt.Contains("XML:com.adobe.xmp", StringComparison.OrdinalIgnoreCase) ||
                        txt.Contains("x:xmpmeta", StringComparison.OrdinalIgnoreCase))
                    {
                        meta.XmpText = (meta.XmpText ?? "") + "\n" + txt;
                    }
                    else
                    {
                        meta.ExtraText.Add(txt.Replace('\0', '='));
                    }
                }
            }
            else if (type == "IEND")
            {
                break;
            }

            s.Position = nextPos;
        }

        return meta.Build();
    }

    // --- WebP ---
    private static ImageMetadataResult ParseWebP(Stream s)
    {
        var meta = new MutableMeta();
        s.Position = 12; // skip RIFF + size + WEBP

        Span<byte> chunkHdr = stackalloc byte[8];
        while (s.Position + 8 <= s.Length)
        {
            if (s.Read(chunkHdr) != 8) break;
            string fourcc = Encoding.ASCII.GetString(chunkHdr.Slice(0, 4));
            uint length = BinaryPrimitives.ReadUInt32LittleEndian(chunkHdr.Slice(4, 4));
            long dataStart = s.Position;
            long paddedLen = length + (length % 2);
            long nextPos = dataStart + paddedLen;
            if (nextPos > s.Length) break;

            if (fourcc == "EXIF" && length >= 8 && length <= 2 * 1024 * 1024)
            {
                var buf = new byte[length];
                if (ReadExact(s, buf))
                {
                    int offset = 0;
                    if (buf.Length > 6 && buf[0] == (byte)'E' && buf[1] == (byte)'x' &&
                        buf[2] == (byte)'i' && buf[3] == (byte)'f' && buf[4] == 0 && buf[5] == 0)
                        offset = 6;
                    using var ms = new MemoryStream(buf, offset, buf.Length - offset, writable: false);
                    ParseTiffInto(ms, meta);
                }
            }
            else if (fourcc == "XMP " && length > 0 && length <= 2 * 1024 * 1024)
            {
                var buf = new byte[length];
                if (ReadExact(s, buf))
                {
                    meta.XmpText = Encoding.UTF8.GetString(buf);
                }
            }

            s.Position = nextPos;
        }

        return meta.Build();
    }

    // --- Core TIFF/EXIF IFD Reader ---
    private static void ParseTiffInto(Stream s, MutableMeta meta)
    {
        if (s.Length < 8) return;
        s.Position = 0;

        Span<byte> hdr = stackalloc byte[8];
        if (s.Read(hdr) != 8) return;

        bool littleEndian;
        if (hdr[0] == (byte)'I' && hdr[1] == (byte)'I') littleEndian = true;
        else if (hdr[0] == (byte)'M' && hdr[1] == (byte)'M') littleEndian = false;
        else return;

        ushort magic = ReadU16(hdr.Slice(2, 2), littleEndian);
        if (magic != 42) return;

        uint ifd0Offset = ReadU32(hdr.Slice(4, 4), littleEndian);
        var visited = new HashSet<uint>();
        ReadIfd(s, ifd0Offset, littleEndian, meta, visited, depth: 0);
    }

    private static void ReadIfd(
        Stream s,
        uint ifdOffset,
        bool littleEndian,
        MutableMeta meta,
        HashSet<uint> visited,
        int depth)
    {
        if (depth > 4 || ifdOffset == 0 || ifdOffset + 2 > s.Length || !visited.Add(ifdOffset))
            return;

        s.Position = ifdOffset;
        Span<byte> cntBuf = stackalloc byte[2];
        if (s.Read(cntBuf) != 2) return;
        ushort count = ReadU16(cntBuf, littleEndian);
        if (count == 0 || count > 2048) return;

        long entriesStart = s.Position;
        var entryBuf = new byte[12];

        for (int i = 0; i < count; i++)
        {
            long entryPos = entriesStart + (long)i * 12;
            if (entryPos + 12 > s.Length) break;
            s.Position = entryPos;
            if (!ReadExact(s, entryBuf)) break;

            ushort tag = ReadU16(entryBuf.AsSpan(0, 2), littleEndian);
            ushort type = ReadU16(entryBuf.AsSpan(2, 2), littleEndian);
            uint numValues = ReadU32(entryBuf.AsSpan(4, 4), littleEndian);
            ReadOnlySpan<byte> valueOrOffset = entryBuf.AsSpan(8, 4);

            switch (tag)
            {
                case 0x8769: // ExifIFD pointer
                {
                    uint subOffset = ReadU32(valueOrOffset, littleEndian);
                    ReadIfd(s, subOffset, littleEndian, meta, visited, depth + 1);
                    break;
                }
                case 0x829A: // ExposureTime (RATIONAL)
                {
                    var val = ReadNumericTagValue(s, type, numValues, valueOrOffset, littleEndian);
                    if (IsValidExposure(val))
                    {
                        meta.ExposureSec = val;
                        meta.ExposureSource = "EXIF";
                    }
                    break;
                }
                case 0x9201: // ShutterSpeedValue (SRATIONAL, APEX Tv)
                {
                    var val = ReadNumericTagValue(s, type, numValues, valueOrOffset, littleEndian);
                    if (val.HasValue && double.IsFinite(val.Value) && val.Value >= -20.0 && val.Value <= 30.0)
                    {
                        meta.ShutterSpeedApex = val.Value;
                    }
                    break;
                }
                case 0x8827: // ISOSpeedRatings / PhotographicSensitivity
                case 0x8833: // ISOSpeed
                {
                    if (!meta.Iso.HasValue)
                    {
                        var val = ReadNumericTagValue(s, type, numValues, valueOrOffset, littleEndian);
                        if (val.HasValue && val.Value >= 1 && val.Value <= 10_000_000)
                            meta.Iso = (int)Math.Round(val.Value);
                    }
                    break;
                }
                case 0x010F: // Make
                {
                    if (string.IsNullOrWhiteSpace(meta.Make))
                        meta.Make = ReadAsciiTagValue(s, type, numValues, valueOrOffset, littleEndian);
                    break;
                }
                case 0x0110: // Model
                {
                    if (string.IsNullOrWhiteSpace(meta.Model))
                        meta.Model = ReadAsciiTagValue(s, type, numValues, valueOrOffset, littleEndian);
                    break;
                }
                case 0x010E: // ImageDescription
                {
                    var desc = ReadAsciiTagValue(s, type, numValues, valueOrOffset, littleEndian);
                    if (!string.IsNullOrWhiteSpace(desc))
                        meta.ExtraText.Add(desc);
                    break;
                }
                case 700: // XMP packet in TIFF
                {
                    if (string.IsNullOrWhiteSpace(meta.XmpText) && numValues > 0 && numValues <= 2 * 1024 * 1024)
                    {
                        var raw = ReadTagBytes(s, type, numValues, valueOrOffset, littleEndian);
                        if (raw is not null && raw.Length > 0)
                            meta.XmpText = Encoding.UTF8.GetString(raw);
                    }
                    break;
                }
            }
        }
    }

    private static int TypeByteSize(ushort type) => type switch
    {
        1 or 2 or 6 or 7 => 1, // BYTE, ASCII, SBYTE, UNDEFINED
        3 or 8 => 2,           // SHORT, SSHORT
        4 or 9 or 11 => 4,     // LONG, SLONG, FLOAT
        5 or 10 or 12 => 8,    // RATIONAL, SRATIONAL, DOUBLE
        _ => 0
    };

    private static byte[]? ReadTagBytes(
        Stream s,
        ushort type,
        uint count,
        ReadOnlySpan<byte> valueOrOffset,
        bool littleEndian)
    {
        int elemSize = TypeByteSize(type);
        if (elemSize == 0 || count == 0) return null;
        long totalBytes = (long)elemSize * count;
        if (totalBytes <= 0 || totalBytes > 2 * 1024 * 1024) return null;

        if (totalBytes <= 4)
            return valueOrOffset.Slice(0, (int)totalBytes).ToArray();

        uint offset = ReadU32(valueOrOffset, littleEndian);
        if (offset + totalBytes > s.Length) return null;

        var buf = new byte[totalBytes];
        s.Position = offset;
        return ReadExact(s, buf) ? buf : null;
    }

    private static string? ReadAsciiTagValue(
        Stream s,
        ushort type,
        uint count,
        ReadOnlySpan<byte> valueOrOffset,
        bool littleEndian)
    {
        if (type != 2 && type != 1 && type != 7) return null;
        if (count > 65536) return null;
        var bytes = ReadTagBytes(s, type, count, valueOrOffset, littleEndian);
        if (bytes is null) return null;
        return Encoding.UTF8.GetString(bytes).TrimEnd('\0').Trim();
    }

    private static double? ReadNumericTagValue(
        Stream s,
        ushort type,
        uint count,
        ReadOnlySpan<byte> valueOrOffset,
        bool littleEndian)
    {
        if (count == 0) return null;
        int elemSize = TypeByteSize(type);
        if (elemSize == 0) return null;

        long totalBytes = (long)elemSize * count;
        byte[] bytes;
        if (totalBytes <= 4)
        {
            bytes = valueOrOffset.Slice(0, elemSize).ToArray();
        }
        else
        {
            uint offset = ReadU32(valueOrOffset, littleEndian);
            if (offset + elemSize > s.Length) return null;
            bytes = new byte[elemSize];
            s.Position = offset;
            if (!ReadExact(s, bytes)) return null;
        }

        return type switch
        {
            1 => bytes[0],
            3 => ReadU16(bytes, littleEndian),
            4 => ReadU32(bytes, littleEndian),
            5 => ReadUnsignedRational(bytes, littleEndian),
            6 => (sbyte)bytes[0],
            8 => ReadI16(bytes, littleEndian),
            9 => ReadI32(bytes, littleEndian),
            10 => ReadSignedRational(bytes, littleEndian),
            11 => littleEndian
                ? BinaryPrimitives.ReadSingleLittleEndian(bytes)
                : BinaryPrimitives.ReadSingleBigEndian(bytes),
            12 => littleEndian
                ? BinaryPrimitives.ReadDoubleLittleEndian(bytes)
                : BinaryPrimitives.ReadDoubleBigEndian(bytes),
            _ => null
        };
    }

    private static double? ReadUnsignedRational(ReadOnlySpan<byte> bytes, bool littleEndian)
    {
        if (bytes.Length < 8) return null;
        uint num = ReadU32(bytes.Slice(0, 4), littleEndian);
        uint den = ReadU32(bytes.Slice(4, 4), littleEndian);
        if (den == 0) return null;
        return (double)num / den;
    }

    private static double? ReadSignedRational(ReadOnlySpan<byte> bytes, bool littleEndian)
    {
        if (bytes.Length < 8) return null;
        int num = ReadI32(bytes.Slice(0, 4), littleEndian);
        int den = ReadI32(bytes.Slice(4, 4), littleEndian);
        if (den == 0) return null;
        return (double)num / den;
    }

    private static double? TryParseExposureFromXmp(string xmp)
    {
        var expMatch = XmpExposureRegex().Match(xmp);
        if (expMatch.Success)
        {
            var raw = expMatch.Groups[1].Success ? expMatch.Groups[1].Value : expMatch.Groups[2].Value;
            var val = ParseFractionOrDouble(raw);
            if (IsValidExposure(val)) return val;
        }

        var shutterMatch = XmpShutterSpeedRegex().Match(xmp);
        if (shutterMatch.Success)
        {
            var raw = shutterMatch.Groups[1].Success ? shutterMatch.Groups[1].Value : shutterMatch.Groups[2].Value;
            var tv = ParseFractionOrDouble(raw);
            if (tv.HasValue && double.IsFinite(tv.Value) && tv.Value >= -20.0 && tv.Value <= 30.0)
            {
                double sec = Math.Pow(2.0, -tv.Value);
                if (IsValidExposure(sec)) return sec;
            }
        }

        return null;
    }

    private static int? TryParseIsoFromXmp(string xmp)
    {
        var m = XmpIsoRegex().Match(xmp);
        if (m.Success && int.TryParse(m.Groups[1].Value, NumberStyles.Integer, CultureInfo.InvariantCulture, out int iso) &&
            iso >= 1 && iso <= 10_000_000)
        {
            return iso;
        }
        return null;
    }

    private static double? TryParseExposureFromText(string text)
    {
        var m = TextExposureRegex().Match(text);
        if (!m.Success) return null;
        var val = ParseFractionOrDouble(m.Groups[1].Value);
        return IsValidExposure(val) ? val : null;
    }

    private static double? ParseFractionOrDouble(string raw)
    {
        var s = raw.Trim();
        if (string.IsNullOrEmpty(s)) return null;
        int slash = s.IndexOf('/');
        if (slash > 0 && slash < s.Length - 1)
        {
            if (double.TryParse(s[..slash].Trim(), NumberStyles.Float, CultureInfo.InvariantCulture, out double num) &&
                double.TryParse(s[(slash + 1)..].Trim(), NumberStyles.Float, CultureInfo.InvariantCulture, out double den) &&
                den != 0)
            {
                return num / den;
            }
            return null;
        }
        return double.TryParse(s, NumberStyles.Float, CultureInfo.InvariantCulture, out double v) ? v : null;
    }

    private static bool ReadExact(Stream s, byte[] buffer)
    {
        int total = 0;
        while (total < buffer.Length)
        {
            int n = s.Read(buffer, total, buffer.Length - total);
            if (n <= 0) return false;
            total += n;
        }
        return true;
    }

    private static ushort ReadU16(ReadOnlySpan<byte> b, bool le) =>
        le ? BinaryPrimitives.ReadUInt16LittleEndian(b) : BinaryPrimitives.ReadUInt16BigEndian(b);

    private static short ReadI16(ReadOnlySpan<byte> b, bool le) =>
        le ? BinaryPrimitives.ReadInt16LittleEndian(b) : BinaryPrimitives.ReadInt16BigEndian(b);

    private static uint ReadU32(ReadOnlySpan<byte> b, bool le) =>
        le ? BinaryPrimitives.ReadUInt32LittleEndian(b) : BinaryPrimitives.ReadUInt32BigEndian(b);

    private static int ReadI32(ReadOnlySpan<byte> b, bool le) =>
        le ? BinaryPrimitives.ReadInt32LittleEndian(b) : BinaryPrimitives.ReadInt32BigEndian(b);

    [GeneratedRegex(@"(?:exif|aux|tiff):ExposureTime\s*(?:=\s*[""']([^""']+)[""']|>\s*([^<\s]+)\s*<)", RegexOptions.IgnoreCase)]
    private static partial Regex XmpExposureRegex();

    [GeneratedRegex(@"exif:ShutterSpeedValue\s*(?:=\s*[""']([^""']+)[""']|>\s*([^<\s]+)\s*<)", RegexOptions.IgnoreCase)]
    private static partial Regex XmpShutterSpeedRegex();

    [GeneratedRegex(@"exif:ISOSpeedRatings[^>]*>(?:\s*<rdf:Seq>\s*<rdf:li>)?\s*(\d+)", RegexOptions.IgnoreCase)]
    private static partial Regex XmpIsoRegex();

    [GeneratedRegex(@"\b(?:EXPTIME|EXPOSURE|ExposureTime)\s*[:=]\s*([0-9]+(?:\.[0-9]+)?(?:\s*/\s*[0-9]+(?:\.[0-9]+)?)?)", RegexOptions.IgnoreCase)]
    private static partial Regex TextExposureRegex();
}
