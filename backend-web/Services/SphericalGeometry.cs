using System.Text.Json;

namespace AstroObservatory.Services;

/// <summary>Small spherical-astronomy helpers shared by overlaps, coverage grid and exports.</summary>
public static class SphericalGeometry
{
    public const double Deg2Rad = Math.PI / 180.0;
    public const double Rad2Deg = 180.0 / Math.PI;

    public readonly record struct Vec3(double X, double Y, double Z)
    {
        public static double Dot(in Vec3 a, in Vec3 b) => a.X * b.X + a.Y * b.Y + a.Z * b.Z;
        public static Vec3 Cross(in Vec3 a, in Vec3 b) =>
            new(a.Y * b.Z - a.Z * b.Y, a.Z * b.X - a.X * b.Z, a.X * b.Y - a.Y * b.X);
    }

    public static Vec3 RaDecToUnitVec(double raDeg, double decDeg)
    {
        double r = raDeg * Deg2Rad;
        double d = decDeg * Deg2Rad;
        double cd = Math.Cos(d);
        return new Vec3(cd * Math.Cos(r), cd * Math.Sin(r), Math.Sin(d));
    }

    public static double AngularSepDeg(double ra1, double dec1, double ra2, double dec2)
    {
        double r1 = ra1 * Deg2Rad, d1 = dec1 * Deg2Rad;
        double r2 = ra2 * Deg2Rad, d2 = dec2 * Deg2Rad;
        double dot = Math.Sin(d1) * Math.Sin(d2) + Math.Cos(d1) * Math.Cos(d2) * Math.Cos(r1 - r2);
        return Math.Acos(Math.Clamp(dot, -1.0, 1.0)) * Rad2Deg;
    }

    /// <summary>Parses a footprint JSON (<c>[[ra,dec],...]</c>) into finite RA/Dec vertices.</summary>
    public static List<(double Ra, double Dec)>? ParseFootprint(string? footprintJson)
    {
        if (string.IsNullOrWhiteSpace(footprintJson)) return null;
        try
        {
            var raw = JsonSerializer.Deserialize<List<List<double>>>(footprintJson);
            if (raw is null || raw.Count < 3) return null;
            var pts = new List<(double Ra, double Dec)>(raw.Count);
            foreach (var pt in raw)
            {
                if (pt.Count >= 2 && double.IsFinite(pt[0]) && double.IsFinite(pt[1]))
                    pts.Add((pt[0], pt[1]));
            }
            return pts.Count >= 3 ? pts : null;
        }
        catch
        {
            return null;
        }
    }

    public static bool PointInPolygon2D(double px, double py, List<(double X, double Y)> poly)
    {
        bool inside = false;
        int n = poly.Count;
        for (int i = 0, j = n - 1; i < n; j = i++)
        {
            var (xi, yi) = poly[i];
            var (xj, yj) = poly[j];
            if (((yi > py) != (yj > py)) && (px < (xj - xi) * (py - yi) / ((yj - yi) + 1e-12) + xi))
                inside = !inside;
        }
        return inside;
    }

    public static List<(double X, double Y)>? ProjectFootprintGnomonic(string? footprintJson, double cRaDeg, double cDecDeg)
    {
        var raw = ParseFootprint(footprintJson);
        if (raw is null) return null;
        double r0 = cRaDeg * Deg2Rad, d0 = cDecDeg * Deg2Rad;
        double sd0 = Math.Sin(d0), cd0 = Math.Cos(d0);
        var pts = new List<(double X, double Y)>(raw.Count);
        foreach (var (ra, dec) in raw)
        {
            double r = ra * Deg2Rad, d = dec * Deg2Rad;
            double sd = Math.Sin(d), cd = Math.Cos(d), dr = r - r0;
            double cosC = sd0 * sd + cd0 * cd * Math.Cos(dr);
            if (cosC <= 0.05) return null;
            double x = (cd * Math.Sin(dr)) / cosC;
            double y = (cd0 * sd - sd0 * cd * Math.Cos(dr)) / cosC;
            pts.Add((x, y));
        }
        return pts.Count >= 3 ? pts : null;
    }

    /// <summary>
    /// Spherical point-in-polygon via the winding number of great-circle edges seen from the point.
    /// Works for any polygon smaller than a hemisphere (including wide-field / fisheye footprints).
    /// </summary>
    public static bool PointInSphericalPolygon(in Vec3 p, Vec3[] poly)
    {
        double total = 0.0;
        int n = poly.Length;
        for (int i = 0; i < n; i++)
        {
            var a = poly[i];
            var b = poly[(i + 1) % n];
            double pa = Vec3.Dot(p, a);
            double pb = Vec3.Dot(p, b);
            double ab = Vec3.Dot(a, b);
            double y = Vec3.Dot(p, Vec3.Cross(a, b));
            double x = ab - pa * pb;
            total += Math.Atan2(y, x);
        }
        return Math.Abs(total) > Math.PI; // ~±2π inside, ~0 outside
    }
}
