package com.astrostacker.sensors

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Pure spherical astronomy and astrophotography exposure helpers (offline, zero dependencies).
 */
object AstronomyMath {

    fun wrap360(deg: Double): Double = ((deg % 360.0) + 360.0) % 360.0

    fun wrapSigned180(deg: Double): Double {
        var d = ((deg + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
        if (d <= -180.0) d += 360.0
        return d
    }

    /** Julian Date from Unix epoch milliseconds (UTC). */
    fun julianDate(epochMs: Long): Double = epochMs / 86_400_000.0 + 2_440_587.5

    /** Greenwich Mean Sidereal Time in degrees [0, 360). */
    fun gmstDeg(epochMs: Long): Double {
        val jd = julianDate(epochMs)
        val d = jd - 2_451_545.0
        val t = d / 36525.0
        val gmst = 280.46061837 +
            360.98564736629 * d +
            0.000387933 * t * t -
            (t * t * t) / 38_710_000.0
        return wrap360(gmst)
    }

    /** Local Sidereal Time in degrees [0, 360) for observer east longitude (deg). */
    fun lstDeg(epochMs: Long, lonDeg: Double): Double = wrap360(gmstDeg(epochMs) + lonDeg)

    /**
     * Converts Equatorial (RA, Dec) in degrees to Horizontal (Alt, Az) in degrees
     * (Az: 0° = North, 90° = East, 180° = South, 270° = West).
     */
    fun raDecToAltAz(
        raDeg: Double,
        decDeg: Double,
        latDeg: Double,
        lonDeg: Double,
        epochMs: Long
    ): Pair<Double, Double> {
        val lst = lstDeg(epochMs, lonDeg)
        val haRad = Math.toRadians(wrapSigned180(lst - raDeg))
        val decRad = Math.toRadians(decDeg)
        val latRad = Math.toRadians(latDeg)

        val sinAlt = (sin(decRad) * sin(latRad) + cos(decRad) * cos(latRad) * cos(haRad))
            .coerceIn(-1.0, 1.0)
        val altRad = asin(sinAlt)

        val y = -cos(decRad) * sin(haRad)
        val x = sin(decRad) * cos(latRad) - cos(decRad) * sin(latRad) * cos(haRad)
        val azDeg = wrap360(Math.toDegrees(atan2(y, x)))
        return Math.toDegrees(altRad) to azDeg
    }

    /**
     * Converts Horizontal (Alt, Az) in degrees to Equatorial (RA, Dec) in degrees.
     */
    fun altAzToRaDec(
        altDeg: Double,
        azDeg: Double,
        latDeg: Double,
        lonDeg: Double,
        epochMs: Long
    ): Pair<Double, Double> {
        val altRad = Math.toRadians(altDeg)
        val azRad = Math.toRadians(azDeg)
        val latRad = Math.toRadians(latDeg)

        val sinDec = (sin(altRad) * sin(latRad) + cos(altRad) * cos(latRad) * cos(azRad))
            .coerceIn(-1.0, 1.0)
        val decRad = asin(sinDec)

        val y = -cos(altRad) * sin(azRad)
        val x = sin(altRad) * cos(latRad) - cos(altRad) * sin(latRad) * cos(azRad)
        val haDeg = Math.toDegrees(atan2(y, x))
        val raDeg = wrap360(lstDeg(epochMs, lonDeg) - haDeg)
        return raDeg to Math.toDegrees(decRad)
    }

    /** Great-circle angular separation in degrees between two spherical points (az/alt or ra/dec). */
    fun angularSeparationDeg(lon1Deg: Double, lat1Deg: Double, lon2Deg: Double, lat2Deg: Double): Double {
        val a1 = Math.toRadians(lat1Deg)
        val a2 = Math.toRadians(lat2Deg)
        val dLat = a2 - a1
        val dLon = Math.toRadians(wrapSigned180(lon2Deg - lon1Deg))
        val s1 = sin(dLat * 0.5)
        val s2 = sin(dLon * 0.5)
        val h = (s1 * s1 + cos(a1) * cos(a2) * s2 * s2).coerceIn(0.0, 1.0)
        return Math.toDegrees(2.0 * asin(kotlin.math.sqrt(h)))
    }

    /**
     * Converts Galactic (l, b) in degrees to Equatorial J2000 (RA, Dec) in degrees.
     * Uses IAU 1958 / Hipparcos J2000 Galactic north pole:
     *   RA_GP = 192.85948°, Dec_GP = +27.12825°, l_NCP = 122.93192°.
     */
    fun galacticToEquatorial(lDeg: Double, bDeg: Double): Pair<Double, Double> {
        val raGp = Math.toRadians(192.85948)
        val decGp = Math.toRadians(27.12825)
        val lNcp = Math.toRadians(122.93192)
        val l = Math.toRadians(lDeg)
        val b = Math.toRadians(bDeg)

        val sinDec = (sin(b) * sin(decGp) + cos(b) * cos(decGp) * cos(lNcp - l)).coerceIn(-1.0, 1.0)
        val dec = asin(sinDec)
        val y = cos(b) * sin(lNcp - l)
        val x = sin(b) * cos(decGp) - cos(b) * sin(decGp) * cos(lNcp - l)
        val ra = wrap360(Math.toDegrees(atan2(y, x) + raGp))
        return ra to Math.toDegrees(dec)
    }

    /**
     * Simplified NPF rule for pinpoint stars on a static tripod:
     *   t = (35 * N + 30 * p) / (f * cos(dec))
     * where N = f-number (aperture), p = pixel pitch in micrometres, f = focal length in mm.
     * Falls back to 500-rule (500 / focal35mm) if parameters are unavailable.
     */
    fun computeNpfExposureSec(
        focalLengthMm: Double,
        aperture: Double,
        pixelPitchUm: Double,
        decDeg: Double = 0.0,
        focalLength35mmEquiv: Double = 0.0
    ): Double {
        val cosDec = cos(Math.toRadians(decDeg.coerceIn(-75.0, 75.0))).coerceAtLeast(0.25)
        if (focalLengthMm > 0.5 && aperture > 0.5 && pixelPitchUm > 0.2) {
            val npf = (35.0 * aperture + 30.0 * pixelPitchUm) / (focalLengthMm * cosDec)
            if (npf.isFinite() && npf > 0.1) return npf
        }
        val f35 = if (focalLength35mmEquiv > 5.0) focalLength35mmEquiv else 26.0
        return (500.0 / f35).coerceIn(0.5, 30.0)
    }

    /** Computes circular standard deviation in degrees from angles in radians. */
    fun circularStdDevDeg(anglesRad: List<Double>): Double {
        if (anglesRad.size < 2) return 0.0
        var sumSin = 0.0
        var sumCos = 0.0
        for (r in anglesRad) {
            sumSin += sin(r)
            sumCos += cos(r)
        }
        val rBar = (hypot(sumSin, sumCos) / anglesRad.size).coerceIn(1e-9, 1.0)
        val sigmaRad = kotlin.math.sqrt((-2.0 * kotlin.math.ln(rBar)).coerceAtLeast(0.0))
        return Math.toDegrees(sigmaRad)
    }

    fun stdDev(values: List<Double>): Double {
        if (values.size < 2) return 0.0
        val mean = values.average()
        var sumSq = 0.0
        for (v in values) {
            val d = v - mean
            sumSq += d * d
        }
        return kotlin.math.sqrt(sumSq / values.size)
    }

    /** Robust median of a non-empty list. */
    fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else 0.5 * (sorted[mid - 1] + sorted[mid])
    }

    /** Robust circular median in [-180, 180) for offset angles in degrees. */
    fun circularMedianSignedDeg(anglesDeg: List<Double>): Double {
        if (anglesDeg.isEmpty()) return 0.0
        if (anglesDeg.size == 1) return wrapSigned180(anglesDeg[0])
        // Anchor around circular mean, then take linear median of wrapped residuals
        var s = 0.0
        var c = 0.0
        for (deg in anglesDeg) {
            val rad = Math.toRadians(deg)
            s += sin(rad)
            c += cos(rad)
        }
        val meanDeg = Math.toDegrees(atan2(s, c))
        val residuals = anglesDeg.map { wrapSigned180(it - meanDeg) }
        return wrapSigned180(meanDeg + median(residuals))
    }

    /** Returns true if angle delta is within tolerance. */
    fun isWithinDegrees(aDeg: Double, bDeg: Double, tolDeg: Double): Boolean =
        abs(wrapSigned180(aDeg - bDeg)) <= tolDeg
}
