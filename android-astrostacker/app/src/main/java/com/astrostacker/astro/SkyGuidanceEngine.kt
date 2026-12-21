package com.astrostacker.astro

import com.astrostacker.data.model.LivePointingState
import com.astrostacker.sensors.AstronomyMath
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Sky coverage grid matching GET /api/coverage/grid (contract §5):
 * row 0 = Dec +90..+85 (top), col 0 = RA 0..5°, value = integration seconds (0 = uncovered).
 */
data class SkyCoverageGrid(
    val raCells: Int,
    val decCells: Int,
    val cells: FloatArray,
    val fetchedAtMs: Long = 0L,
    val fromFallback: Boolean = false
) {
    fun valueAt(raDeg: Double, decDeg: Double): Float {
        if (raCells <= 0 || decCells <= 0 || cells.size < raCells * decCells) return 0f
        val ra = AstronomyMath.wrap360(raDeg)
        val col = ((ra / 360.0) * raCells).toInt().coerceIn(0, raCells - 1)
        val row = (((90.0 - decDeg) / 180.0) * decCells).toInt().coerceIn(0, decCells - 1)
        return cells[row * raCells + col]
    }
}

data class SkyGuidanceState(
    val enabled: Boolean = false,
    val isLoading: Boolean = false,
    val hasCoverageData: Boolean = false,
    val fromFallback: Boolean = false,
    val error: String? = null,
    val currentFovCoveragePct: Int = 0,
    val targetAzDeg: Double? = null,
    val targetAltDeg: Double? = null,
    val targetRaDeg: Double? = null,
    val targetDecDeg: Double? = null,
    val angularDistDeg: Double? = null,
    val deltaAzDeg: Double = 0.0,
    val deltaAltDeg: Double = 0.0,
    val uncoveredClusterSize: Int = 0
)

enum class MosaicPlanMode(val label: String) {
    LOCAL_3X3("Região atual 3×3"),
    SKY_ABOVE_30("Céu acima de 30°"),
    GALACTIC_BAND("Faixa galáctica visível")
}

data class MosaicTile(
    val index: Int,
    val targetAzDeg: Double,
    val targetAltDeg: Double,
    val captured: Boolean = false,
    val captureId: String? = null
)

data class MosaicPlanState(
    val active: Boolean = false,
    val mode: MosaicPlanMode = MosaicPlanMode.LOCAL_3X3,
    val tiles: List<MosaicTile> = emptyList(),
    val currentTileIndex: Int = 0,
    val autoTriggerEnabled: Boolean = true,
    val steadyHoldSec: Float = 0f,
    val toleranceDeg: Float = 3.0f
) {
    val currentTile: MosaicTile?
        get() = tiles.getOrNull(currentTileIndex)
    val completedCount: Int
        get() = tiles.count { it.captured }
    val isComplete: Boolean
        get() = tiles.isNotEmpty() && tiles.all { it.captured }
}

/**
 * Computes guided uncovered-sky targets and automatic alt/az mosaic tile grids with ~30% overlap.
 */
object SkyGuidanceEngine {

    private const val MIN_GUIDED_ALT_DEG = 25.0

    fun computeGuidance(
        grid: SkyCoverageGrid?,
        pointing: LivePointingState,
        fovH: Double,
        fovV: Double,
        epochMs: Long = System.currentTimeMillis()
    ): SkyGuidanceState {
        if (grid == null || !pointing.hasGpsFix) {
            return SkyGuidanceState(
                enabled = true,
                hasCoverageData = grid != null,
                fromFallback = grid?.fromFallback == true,
                error = if (!pointing.hasGpsFix) "Aguardando GPS para calcular coordenadas do céu" else null
            )
        }

        val raStep = 360.0 / grid.raCells
        val decStep = 180.0 / grid.decCells
        val halfH = max(fovH, 5.0) * 0.5
        val halfV = max(fovV, 5.0) * 0.5

        // 1. Estimate current FOV coverage % on a 5x5 sample grid across the live FOV
        var fovCovered = 0
        var fovTotal = 0
        val cosLiveAlt = cos(Math.toRadians(pointing.altitudeDeg)).coerceAtLeast(0.15)
        for (iy in -2..2) {
            val sampleAlt = (pointing.altitudeDeg + iy * (halfV * 0.45)).coerceIn(-89.0, 89.0)
            for (ix in -2..2) {
                val sampleAz = AstronomyMath.wrap360(pointing.azimuthTrueDeg + ix * (halfH * 0.45) / cosLiveAlt)
                val (sRa, sDec) = AstronomyMath.altAzToRaDec(
                    altDeg = sampleAlt,
                    azDeg = sampleAz,
                    latDeg = pointing.latitude,
                    lonDeg = pointing.longitude,
                    epochMs = epochMs
                )
                if (grid.valueAt(sRa, sDec) > 0f) fovCovered++
                fovTotal++
            }
        }
        val fovCoveragePct = if (fovTotal > 0) ((fovCovered * 100.0) / fovTotal).roundToInt() else 0

        // 2. Find nearest large uncovered region above 25° altitude
        var bestScore = Double.NEGATIVE_INFINITY
        var bestAz = 0.0
        var bestAlt = 0.0
        var bestRa = 0.0
        var bestDec = 0.0
        var bestDist = 0.0
        var bestCluster = 0

        for (row in 0 until grid.decCells) {
            val dec = 90.0 - (row + 0.5) * decStep
            for (col in 0 until grid.raCells) {
                if (grid.cells[row * grid.raCells + col] > 0f) continue
                val ra = (col + 0.5) * raStep
                val (alt, az) = AstronomyMath.raDecToAltAz(
                    raDeg = ra,
                    decDeg = dec,
                    latDeg = pointing.latitude,
                    lonDeg = pointing.longitude,
                    epochMs = epochMs
                )
                if (alt < MIN_GUIDED_ALT_DEG) continue

                // Count uncovered cells in 3x3 neighborhood to favor large uncovered holes
                var cluster = 0
                for (dr in -1..1) {
                    val rr = row + dr
                    if (rr !in 0 until grid.decCells) continue
                    for (dc in -1..1) {
                        val cc = (col + dc + grid.raCells) % grid.raCells
                        if (grid.cells[rr * grid.raCells + cc] <= 0f) cluster++
                    }
                }

                val dist = AstronomyMath.angularSeparationDeg(pointing.azimuthTrueDeg, pointing.altitudeDeg, az, alt)
                // Prefer large uncovered clusters near current pointing and well above horizon
                val score = cluster * 12.0 - dist * 0.65 + min(alt, 70.0) * 0.15
                if (score > bestScore) {
                    bestScore = score
                    bestAz = az
                    bestAlt = alt
                    bestRa = ra
                    bestDec = dec
                    bestDist = dist
                    bestCluster = cluster
                }
            }
        }

        if (bestCluster == 0) {
            return SkyGuidanceState(
                enabled = true,
                hasCoverageData = true,
                fromFallback = grid.fromFallback,
                currentFovCoveragePct = fovCoveragePct
            )
        }

        val dAz = AstronomyMath.wrapSigned180(bestAz - pointing.azimuthTrueDeg)
        val dAlt = bestAlt - pointing.altitudeDeg

        return SkyGuidanceState(
            enabled = true,
            hasCoverageData = true,
            fromFallback = grid.fromFallback,
            currentFovCoveragePct = fovCoveragePct,
            targetAzDeg = bestAz,
            targetAltDeg = bestAlt,
            targetRaDeg = bestRa,
            targetDecDeg = bestDec,
            angularDistDeg = bestDist,
            deltaAzDeg = dAz,
            deltaAltDeg = dAlt,
            uncoveredClusterSize = bestCluster
        )
    }

    /**
     * Generates an alt/az tile grid with ~30% overlap (step = 0.70 * FOV) for the chosen mode.
     */
    fun generateMosaicPlan(
        mode: MosaicPlanMode,
        pointing: LivePointingState,
        fovHDeg: Double,
        fovVDeg: Double,
        grid: SkyCoverageGrid? = null,
        epochMs: Long = System.currentTimeMillis()
    ): MosaicPlanState {
        val fovH = fovHDeg.coerceIn(5.0, 90.0)
        val fovV = fovVDeg.coerceIn(5.0, 90.0)
        val stepAlt = (fovV * 0.70).coerceAtLeast(3.0)
        val stepAzBase = (fovH * 0.70).coerceAtLeast(3.0)
        val tolerance = max(2.5, min(fovH, fovV) * 0.12).toFloat().coerceIn(2.0f, 6.0f)

        val tiles = mutableListOf<MosaicTile>()
        var idx = 0

        when (mode) {
            MosaicPlanMode.LOCAL_3X3 -> {
                val centerAlt = pointing.altitudeDeg.coerceIn(20.0, 78.0)
                val centerAz = pointing.azimuthTrueDeg
                for ((rowIdx, r) in (-1..1).withIndex()) {
                    val alt = (centerAlt + r * stepAlt).coerceIn(15.0, 86.0)
                    val cosAlt = cos(Math.toRadians(alt)).coerceAtLeast(0.22)
                    val stepAz = stepAzBase / cosAlt
                    val cols = if (rowIdx % 2 == 0) (-1..1).toList() else (1 downTo -1).toList()
                    for (c in cols) {
                        val az = AstronomyMath.wrap360(centerAz + c * stepAz)
                        tiles.add(MosaicTile(idx++, az, alt))
                    }
                }
            }

            MosaicPlanMode.SKY_ABOVE_30 -> {
                var alt = 30.0 + fovV * 0.35
                var ringIdx = 0
                while (alt <= 84.0) {
                    val cosAlt = cos(Math.toRadians(alt)).coerceAtLeast(0.18)
                    val azCount = max(1, (360.0 / (stepAzBase / cosAlt)).roundToInt())
                    val azStep = 360.0 / azCount
                    val order = if (ringIdx % 2 == 0) (0 until azCount).toList() else (azCount - 1 downTo 0).toList()
                    for (k in order) {
                        val az = AstronomyMath.wrap360(pointing.azimuthTrueDeg + k * azStep)
                        // Skip tiles that are already covered when coverage grid + GPS are available
                        val alreadyCovered = if (grid != null && pointing.hasGpsFix) {
                            val (ra, dec) = AstronomyMath.altAzToRaDec(alt, az, pointing.latitude, pointing.longitude, epochMs)
                            grid.valueAt(ra, dec) > 0f
                        } else {
                            false
                        }
                        if (!alreadyCovered) {
                            tiles.add(MosaicTile(idx++, az, alt))
                        }
                    }
                    alt += stepAlt
                    ringIdx++
                }
                if (tiles.isEmpty()) {
                    // Fallback: include all rings if everything was already covered
                    tiles.add(MosaicTile(0, pointing.azimuthTrueDeg, max(35.0, pointing.altitudeDeg)))
                }
            }

            MosaicPlanMode.GALACTIC_BAND -> {
                if (pointing.hasGpsFix) {
                    val candidates = mutableListOf<Pair<Double, Double>>() // (az, alt)
                    var l = 0.0
                    while (l < 360.0) {
                        val (ra, dec) = AstronomyMath.galacticToEquatorial(l, 0.0)
                        val (alt, az) = AstronomyMath.raDecToAltAz(ra, dec, pointing.latitude, pointing.longitude, epochMs)
                        if (alt >= 25.0) {
                            candidates.add(az to alt)
                        }
                        l += 4.0
                    }
                    // Thin candidates along the visible galactic arc using ~70% FOV spacing
                    for ((az, alt) in candidates) {
                        val tooClose = tiles.any { t ->
                            AstronomyMath.angularSeparationDeg(t.targetAzDeg, t.targetAltDeg, az, alt) < stepAzBase * 0.85
                        }
                        if (!tooClose) {
                            tiles.add(MosaicTile(idx++, az, alt))
                        }
                    }
                    // Sort tiles by proximity along the arc starting from nearest to current pointing
                    if (tiles.size > 1) {
                        val ordered = mutableListOf<MosaicTile>()
                        val remaining = tiles.toMutableList()
                        var curAz = pointing.azimuthTrueDeg
                        var curAlt = pointing.altitudeDeg
                        while (remaining.isNotEmpty()) {
                            val next = remaining.minBy {
                                AstronomyMath.angularSeparationDeg(curAz, curAlt, it.targetAzDeg, it.targetAltDeg)
                            }
                            remaining.remove(next)
                            ordered.add(next.copy(index = ordered.size))
                            curAz = next.targetAzDeg
                            curAlt = next.targetAltDeg
                        }
                        tiles.clear()
                        tiles.addAll(ordered)
                    }
                }
                // If GPS unavailable or galactic band is below 25°, fall back to 1x5 arc around current pointing
                if (tiles.isEmpty()) {
                    val baseAlt = pointing.altitudeDeg.coerceIn(25.0, 75.0)
                    val cosAlt = cos(Math.toRadians(baseAlt)).coerceAtLeast(0.25)
                    for (k in -2..2) {
                        val az = AstronomyMath.wrap360(pointing.azimuthTrueDeg + k * (stepAzBase / cosAlt))
                        tiles.add(MosaicTile(idx++, az, baseAlt))
                    }
                }
            }
        }

        return MosaicPlanState(
            active = true,
            mode = mode,
            tiles = tiles,
            currentTileIndex = 0,
            autoTriggerEnabled = true,
            steadyHoldSec = 0f,
            toleranceDeg = tolerance
        )
    }

    /** Angular error in degrees from live pointing to a target tile. */
    fun errorToTileDeg(pointing: LivePointingState, tile: MosaicTile): Double =
        AstronomyMath.angularSeparationDeg(
            pointing.azimuthTrueDeg,
            pointing.altitudeDeg,
            tile.targetAzDeg,
            tile.targetAltDeg
        )
}
