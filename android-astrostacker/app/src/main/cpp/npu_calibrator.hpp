#pragma once

#include <string>

namespace astro {

struct RawCalibrationAnalysis {
    float blackFloorAdu = 0.0f;
    float whiteCeilingAdu = 0.0f;
    float effectiveWhiteLevel = 1023.0f;
    float skyMedianLinear = 0.0f;
    float skyP90Linear = 0.0f;
    float frameP999Linear = 0.0f;
    float skyNoiseSigmaLinear = 0.0f;
    float totalSaturatedPct = 0.0f;
    float skySaturatedPct = 0.0f;
    float headroomStops = 0.0f;
    int starCount = 0;
    float medianFwhmPx = 0.0f;
    float sharpnessEnergy = 0.0f;

    // Neural spatial quality & closed-loop exposure scores
    float npuSkyScore = 0.0f;
    float npuHighlightScore = 0.0f;
    float npuSharpnessScore = 0.0f;
    float npuHorizonGlare = 0.0f;
    float npuRecommendedEvShift = 0.0f;
    float npuOverallScore = 0.0f;

    float inferenceTimeMs = 0.0f;
    std::string acceleratorUsed;
};

/**
 * Probes available on-device hardware accelerators (Qualcomm Hexagon cDSP / QNN,
 * Adreno OpenCL GPU Compute, Android NNAPI hardware delegates, and ARMv8 NEON SIMD)
 * and returns a human-readable hardware summary string.
 */
std::string getHardwareAcceleratorSummary();

/**
 * Analyzes a packed 16-bit Bayer RAW test capture using hardware acceleration
 * (Adreno OpenCL GPU grid reduction + NNAPI Spatial Conv2D/MLP evaluator + SIMD star PSF
 * & radiometric analyzer) to drive closed-loop exposure, ISO, and focus calibration.
 */
bool analyzeRawCalibrationFrame(
    const std::string& rawPath,
    int width,
    int height,
    int cfaPattern,
    const float blackLevel[4],
    float whiteLevel,
    RawCalibrationAnalysis& outAnalysis
);

} // namespace astro
