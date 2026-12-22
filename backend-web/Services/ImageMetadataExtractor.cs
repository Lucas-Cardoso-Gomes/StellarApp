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

public sealed record DetailedImageMetadataResult(
    double? ExposureSec,
    string? ExposureSource,
    int? Iso,
    string? DeviceModel,
    long? FileSizeBytes,
    string? FileFormat,
    int? ImageWidth,
    int? ImageHeight,
    int? BitsPerSample,
    double? FNumber,
    double? FocalLengthMm,
    int? FocalLength35mm,
    string? Software,
    string? ExifCaptureTime);

/// <summary>
/// Zero-dependency, offline-friendly image metadata extractor for JPEG, TIFF, PNG, and WebP.
/// Reads EXIF, XMP, and image container headers (JPEG SOF, PNG IHDR, WebP VP8/VP8L/VP8X, TIFF IFD).
/// </summary>
public static partial class ImageMetadataExtractor
{
    private const double MinValidExposureSec = 1e-6;
    private const double MaxValidExposureSec = 86400.0 * 30.0; // 30 days upper sanity bound

    public static ImageMetadataResult ExtractFromFile(string filePath)
    {
        var detailed = ExtractDetailedFromFile(filePath);
        return new ImageMetadataResult(
            detailed.ExposureSec,
            detailed.ExposureSource,
            detailed.Iso,
            detailed.DeviceModel);
    }

    public static DetailedImageMetadataResult ExtractDetailedFromFile(string filePath)
    {
        if (string.IsNullOrWhiteSpace(filePath) || !File.Exists(filePath))
            return EmptyDetailed();

        try
        {
            using var fs = new FileStream(filePath, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
            long fileSize = fs.Length;
            if (fileSize < 12)
                return EmptyDetailed(fileSize);

            Span<byte> sig = stackalloc byte[12];
            int read = fs.Read(sig);
            if (read < 12)
                return EmptyDetailed(fileSize);

            fs.Position = 0;

            // JPEG: FF D8
            if (sig[0] == 0xFF && sig[1] == 0xD8)
                return ParseJpeg(fs, fileSize);

            // TIFF: II 2A 00 or MM 00 2A
            if ((sig[0] == (byte)'I' && sig[1] == (byte)'I' && sig[2] == 0x2A && sig[3] == 0x00) ||
                (sig[0] == (byte)'M' && sig[1] == (byte)'M' && sig[2] == 0x00 && sig[3] == 0x2A))
                return ParseTiffStream(fs, fileSize);

            // PNG: 89 50 4E 47 0D 0A 1A 0A
            if (sig[0] == 0x89 && sig[1] == 0x50 && sig[2] == 0x4E && sig[3] == 0x47 &&
                sig[4] == 0x0D && sig[5] == 0x0A && sig[6] == 0x1A && sig[7] == 0x0A)
                return ParsePng(fs, fileSize);

            // WebP: RIFF .... WEBP
            if (sig[0] == (byte)'R' && sig[1] == (byte)'I' && sig[2] == (byte)'F' && sig[3] == (byte)'F' &&
                sig[8] == (byte)'W' && sig[9] == (byte)'E' && sig[10] == (byte)'B' && sig[11] == (byte)'P')
                return ParseWebP(fs, fileSize);

            return EmptyDetailed(fileSize);
        }
        catch
        {
            return EmptyDetailed();
        }
    }

    public static (string CapturedAt, string DateSource) ResolveCaptureDate(
        string? timestampUtc,
        string? exifCaptureTime,
        string? imageFileName,
        DateTime createdUtc)
    {
        if (!string.IsNullOrWhiteSpace(timestampUtc))
            return (timestampUtc.Trim(), "TELEMETRY");

        if (!string.IsNullOrWhiteSpace(exifCaptureTime))
            return (exifCaptureTime.Trim(), "EXIF");

        var fromName = TryParseDateFromFileName(imageFileName);
        if (!string.IsNullOrWhiteSpace(fromName))
            return (fromName, "FILENAME");

        return (createdUtc.ToString("O", CultureInfo.InvariantCulture), "IMPORT");
    }

    private static string? TryParseDateFromFileName(string? fileName)
    {
        if (string.IsNullOrWhiteSpace(fileName)) return null;
        var baseName = Path.GetFileNameWithoutExtension(fileName);
        if (string.IsNullOrWhiteSpace(baseName)) return null;

        var m = FileNameDateRegex().Match(baseName);
        if (!m.Success) return null;

        if (!int.TryParse(m.Groups["y"].Value, NumberStyles.None, CultureInfo.InvariantCulture, out int y) ||
            !int.TryParse(m.Groups["m"].Value, NumberStyles.None, CultureInfo.InvariantCulture, out int mo) ||
            !int.TryParse(m.Groups["d"].Value, NumberStyles.None, CultureInfo.InvariantCulture, out int d))
        {
            return null;
        }

        if (mo < 1 || mo > 12 || d < 1 || d > DateTime.DaysInMonth(y, mo))
            return null;

        if (m.Groups["hms"].Success && m.Groups["hms"].Value.Length == 6)
        {
            var hms = m.Groups["hms"].Value;
            if (int.TryParse(hms.AsSpan(0, 2), NumberStyles.None, CultureInfo.InvariantCulture, out int hh) &&
                int.TryParse(hms.AsSpan(2, 2), NumberStyles.None, CultureInfo.InvariantCulture, out int mm) &&
                int.TryParse(hms.AsSpan(4, 2), NumberStyles.None, CultureInfo.InvariantCulture, out int ss) &&
                hh is >= 0 and <= 23 && mm is >= 0 and <= 59 && ss is >= 0 and <= 59)
            {
                return $"{y:D4}-{mo:D2}-{d:D2} {hh:D2}:{mm:D2}:{ss:D2}";
            }
        }

        return $"{y:D4}-{mo:D2}-{d:D2}";
    }

    private static DetailedImageMetadataResult EmptyDetailed(long? fileSize = null) =>
        new(null, null, null, null, fileSize, null, null, null, null, null, null, null, null, null);

    private sealed class MutableMeta
    {
        public long? FileSizeBytes;
        public string? FileFormat;
        public int? HeaderWidth;
        public int? HeaderHeight;
        public int? IfdWidth;
        public int? IfdHeight;
        public int? ExifWidth;
        public int? ExifHeight;
        public int? BitsPerSample;

        public double? ExposureSec;
        public string? ExposureSource;
        public double? ShutterSpeedApex;
        public int? Iso;
        public double? FNumber;
        public double? FocalLengthMm;
        public int? FocalLength35mm;
        public string? Make;
        public string? Model;
        public string? Software;
        public string? DateTimeOriginal;
        public string? DateTimeDigitized;
        public string? DateTimeBasic;
        public string? XmpText;
        public readonly List<string> ExtraText = new();

        public DetailedImageMetadataResult Build()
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
            int? width = HeaderWidth ?? ExifWidth ?? IfdWidth;
            int? height = HeaderHeight ?? ExifHeight ?? IfdHeight;
            if (width is <= 0) width = null;
            if (height is <= 0) height = null;

            string? exifCaptureTime = NormalizeExifDateTime(DateTimeOriginal)
                ?? NormalizeExifDateTime(DateTimeDigitized)
                ?? NormalizeExifDateTime(DateTimeBasic);

            return new DetailedImageMetadataResult(
                exp,
                src,
                Iso,
                device,
                FileSizeBytes,
                FileFormat,
                width,
                height,
                BitsPerSample is > 0 ? BitsPerSample : null,
                FNumber,
                FocalLengthMm,
                FocalLength35mm,
                string.IsNullOrWhiteSpace(Software) ? null : Software.Trim(),
                exifCaptureTime);
        }
    }

    private static string? NormalizeExifDateTime(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return null;
        var s = raw.Trim();
        if (s.StartsWith("0000:00:00", StringComparison.Ordinal)) return null;
        var m = ExifDateTimeRegex().Match(s);
        if (m.Success)
        {
            return $"{m.Groups[1].Value}-{m.Groups[2].Value}-{m.Groups[3].Value}{m.Groups[4].Value}";
        }
        return s;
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
    private static DetailedImageMetadataResult ParseJpeg(Stream s, long fileSize)
    {
        var meta = new MutableMeta
        {
            FileSizeBytes = fileSize,
            FileFormat = "JPEG"
        };
        s.Position = 2; // skip FF D8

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

            if (marker is >= 0xC0 and <= 0xCB && marker != 0xC4 && marker != 0xC8 && payloadLen >= 5) // SOF0..SOF11
            {
                var sofBuf = new byte[5];
                if (ReadExact(s, sofBuf))
                {
                    int precision = sofBuf[0];
                    int h = BinaryPrimitives.ReadUInt16BigEndian(sofBuf.AsSpan(1, 2));
                    int w = BinaryPrimitives.ReadUInt16BigEndian(sofBuf.AsSpan(3, 2));
                    if (w > 0 && h > 0)
                    {
                        meta.HeaderWidth ??= w;
                        meta.HeaderHeight ??= h;
                    }
                    if (precision > 0)
                    {
                        meta.BitsPerSample ??= precision;
                    }
                }
            }
            else if (marker == 0xE1 && payloadLen > 6 && payloadLen <= 2 * 1024 * 1024) // APP1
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
    private static DetailedImageMetadataResult ParseTiffStream(Stream s, long fileSize)
    {
        var meta = new MutableMeta
        {
            FileSizeBytes = fileSize,
            FileFormat = "TIFF"
        };
        ParseTiffInto(s, meta);
        return meta.Build();
    }

    // --- PNG ---
    private static DetailedImageMetadataResult ParsePng(Stream s, long fileSize)
    {
        var meta = new MutableMeta
        {
            FileSizeBytes = fileSize,
            FileFormat = "PNG"
        };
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

            if (type == "IHDR" && length >= 13)
            {
                var ihdr = new byte[13];
                if (ReadExact(s, ihdr))
                {
                    uint w = BinaryPrimitives.ReadUInt32BigEndian(ihdr.AsSpan(0, 4));
                    uint h = BinaryPrimitives.ReadUInt32BigEndian(ihdr.AsSpan(4, 4));
                    byte bitDepth = ihdr[8];
                    if (w > 0 && w <= int.MaxValue && h > 0 && h <= int.MaxValue)
                    {
                        meta.HeaderWidth = (int)w;
                        meta.HeaderHeight = (int)h;
                    }
                    if (bitDepth > 0)
                    {
                        meta.BitsPerSample = bitDepth;
                    }
                }
            }
            else if (type == "eXIf" && length >= 8 && length <= 2 * 1024 * 1024)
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
    private static DetailedImageMetadataResult ParseWebP(Stream s, long fileSize)
    {
        var meta = new MutableMeta
        {
            FileSizeBytes = fileSize,
            FileFormat = "WEBP"
        };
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

            if (fourcc == "VP8 " && length >= 10)
            {
                var buf = new byte[10];
                if (ReadExact(s, buf) && buf[3] == 0x9D && buf[4] == 0x01 && buf[5] == 0x2A)
                {
                    int w = BinaryPrimitives.ReadUInt16LittleEndian(buf.AsSpan(6, 2)) & 0x3FFF;
                    int h = BinaryPrimitives.ReadUInt16LittleEndian(buf.AsSpan(8, 2)) & 0x3FFF;
                    if (w > 0 && h > 0)
                    {
                        meta.HeaderWidth ??= w;
                        meta.HeaderHeight ??= h;
                    }
                    meta.BitsPerSample ??= 8;
                }
            }
            else if (fourcc == "VP8L" && length >= 5)
            {
                var buf = new byte[5];
                if (ReadExact(s, buf) && buf[0] == 0x2F)
                {
                    uint bits = BinaryPrimitives.ReadUInt32LittleEndian(buf.AsSpan(1, 4));
                    int w = (int)(bits & 0x3FFF) + 1;
                    int h = (int)((bits >> 14) & 0x3FFF) + 1;
                    if (w > 0 && h > 0)
                    {
                        meta.HeaderWidth ??= w;
                        meta.HeaderHeight ??= h;
                    }
                    meta.BitsPerSample ??= 8;
                }
            }
            else if (fourcc == "VP8X" && length >= 10)
            {
                var buf = new byte[10];
                if (ReadExact(s, buf))
                {
                    int w = 1 + (buf[4] | (buf[5] << 8) | (buf[6] << 16));
                    int h = 1 + (buf[7] | (buf[8] << 8) | (buf[9] << 16));
                    if (w > 0 && h > 0)
                    {
                        meta.HeaderWidth ??= w;
                        meta.HeaderHeight ??= h;
                    }
                    meta.BitsPerSample ??= 8;
                }
            }
            else if (fourcc == "EXIF" && length >= 8 && length <= 2 * 1024 * 1024)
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
                case 0x0100: // ImageWidth
                {
                    var val = ReadNumericTagValue(s, type, numValues, valueOrOffset, littleEndian);
                    if (val.HasValue && val.Value >= 1 && val.Value <= 1_000_000 && !meta.IfdWidth.HasValue)
                        meta.IfdWidth = (int)Math.Round(val.Value);
                    break;
                }
                case 0x0101: // ImageLength
                {
                    var val = ReadNumericTagValue(s, type, numValues, valueOrOffset, littleEndian);
                    if (val.HasValue && val.Value >= 1 && val.Value <= 1_000_000 && !meta.IfdHeight.HasValue)
                        meta.IfdHeight = (int)Math.Round(val.Value);
                    break;
                }
                case 0x0102: // BitsPerSample
                {
                    var val = ReadNumericTagValue(s, type, numValues, valueOrOffset, littleEndian);
                    if (val.HasValue && val.Value >= 1 && val.Value <= 64 && !meta.BitsPerSample.HasValue)
                        meta.BitsPerSample = (int)Math.Round(val.Value);
                    break;
                }
                case 0xA002: // PixelXDimension
                {
                    var val = ReadNumericTagValue(s, type, numValues, valueOrOffset, littleEndian);
                    if (val.HasValue && val.Value >= 1 && val.Value <= 1_000_000)
                        meta.ExifWidth = (int)Math.Round(val.Value);
                    break;
                }
                case 0xA003: // PixelYDimension
                {
                    var val = ReadNumericTagValue(s, type, numValues, valueOrOffset, littleEndian);
                    if (val.HasValue && val.Value >= 1 && val.Value <= 1_000_000)
                        meta.ExifHeight = (int)Math.Round(val.Value);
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
                case 0x829D: // FNumber (RATIONAL)
                {
                    var val = ReadNumericTagValue(s, type, numValues, valueOrOffset, littleEndian);
                    if (val.HasValue && double.IsFinite(val.Value) && val.Value >= 0.5 && val.Value <= 64.0)
                    {
                        meta.FNumber = Math.Round(val.Value, 2);
                    }
                    break;
                }
                case 0x920A: // FocalLength (RATIONAL)
                {
                    var val = ReadNumericTagValue(s, type, numValues, valueOrOffset, littleEndian);
                    if (val.HasValue && double.IsFinite(val.Value) && val.Value >= 0.5 && val.Value <= 10_000.0)
                    {
                        meta.FocalLengthMm = Math.Round(val.Value, 2);
                    }
                    break;
                }
                case 0xA405: // FocalLengthIn35mmFilm (SHORT)
                {
                    var val = ReadNumericTagValue(s, type, numValues, valueOrOffset, littleEndian);
                    if (val.HasValue && double.IsFinite(val.Value))
                    {
                        int fl35 = (int)Math.Round(val.Value);
                        if (fl35 >= 1 && fl35 <= 2000)
                            meta.FocalLength35mm = fl35;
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
                case 0x0131: // Software
                {
                    if (string.IsNullOrWhiteSpace(meta.Software))
                        meta.Software = ReadAsciiTagValue(s, type, numValues, valueOrOffset, littleEndian);
                    break;
                }
                case 0x0132: // DateTime
                {
                    if (string.IsNullOrWhiteSpace(meta.DateTimeBasic))
                        meta.DateTimeBasic = ReadAsciiTagValue(s, type, numValues, valueOrOffset, littleEndian);
                    break;
                }
                case 0x9003: // DateTimeOriginal
                {
                    if (string.IsNullOrWhiteSpace(meta.DateTimeOriginal))
                        meta.DateTimeOriginal = ReadAsciiTagValue(s, type, numValues, valueOrOffset, littleEndian);
                    break;
                }
                case 0x9004: // DateTimeDigitized
                {
                    if (string.IsNullOrWhiteSpace(meta.DateTimeDigitized))
                        meta.DateTimeDigitized = ReadAsciiTagValue(s, type, numValues, valueOrOffset, littleEndian);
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

    [GeneratedRegex(@"^(\d{4}):(\d{2}):(\d{2})(.*)$")]
    private static partial Regex ExifDateTimeRegex();

    [GeneratedRegex(@"(?<y>20\d{2})[-_]?(?<m>\d{2})[-_]?(?<d>\d{2})(?:[-_ ]?(?<hms>\d{6}))?")]
    private static partial Regex FileNameDateRegex();
}
