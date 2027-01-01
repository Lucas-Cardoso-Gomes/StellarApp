#pragma once

#include <array>
#include <cstdint>
#include <string>
#include <vector>
#include <opencv2/core.hpp>

namespace astro {

/**
 * Small linear pedestal preserved through 16-bit demosaic, warp, and stacking
 * so negative Gaussian read-noise fluctuations are not rectified to zero before
 * frame averaging. Subtracted cleanly after stacking.
 */
constexpr float kRawPedestalU16 = 1024.0f;
constexpr float kRawPedestal = kRawPedestalU16 / 65535.0f;

/** Fixed-point scale for packed Master Flat gain maps: gain = rawU16 / kFlatGainScaleU16 (up to ~8x). */
constexpr float kFlatGainScaleU16 = 8192.0f;

struct LensShadingGrid {
    const float* gains = nullptr; // rows * cols * 4 in Android [R, Geven, Godd, B] order
    int cols = 0;
    int rows = 0;

    bool valid() const {
        return gains != nullptr && cols >= 2 && rows >= 2;
    }
};

/**
 * Master dark frame (packed RAW16, same geometry as light frames) plus the black levels that
 * were in effect when it was captured. Per-pixel dark current = dark - darkBlack[channel].
 * It is subtracted from each light frame BEFORE hot-pixel filtering.
 */
struct MasterDark {
    cv::Mat raw16;                 // CV_16UC1, height x width
    float black[4] = {0, 0, 0, 0}; // (y0x0, y0x1, y1x0, y1x1)

    bool valid(int width, int height) const {
        return !raw16.empty() && raw16.cols == width && raw16.rows == height && raw16.type() == CV_16UC1;
    }
};

/**
 * Pre-normalized per-pixel Bayer Master Flat gain map (CV_16UC1, gain = value / kFlatGainScaleU16).
 * Each Bayer sub-channel (y%2, x%2) is normalized independently to 1.0 at the optical center so
 * flat-fielding eliminates circular vignetting and dust donuts without shifting white balance.
 */
struct MasterFlat {
    cv::Mat gain16; // CV_16UC1, height x width

    bool valid(int width, int height) const {
        return !gain16.empty() && gain16.cols == width && gain16.rows == height && gain16.type() == CV_16UC1;
    }
};

struct FlatBuildMetrics {
    float centerMedianNorm = 0.0f;
    float cornerToCenterRatio = 1.0f;
    float maxGain = 1.0f;
    float saturatedPct = 0.0f;
};

/** Global cooperative cancellation flag checked by long native loops (stacking, darks). */
void requestStackCancel();
void resetStackCancel();
bool isStackCancelled();

/** Loads a packed RAW16 file into a CV_16UC1 matrix (empty on failure). */
cv::Mat loadRaw16(const std::string& path, int width, int height);

/**
 * Strips Camera2 row stride padding (if any) and writes tightly packed
 * 16-bit little-endian Bayer pixels to disk.
 */
bool saveRaw16Buffer(
    const uint8_t* data,
    int dataSizeBytes,
    int width,
    int height,
    int rowStrideBytes,
    const std::string& outPath
);

/**
 * Loads a packed 16-bit RAW Bayer file, validates sensor bit depth against whiteLevel,
 * applies per-channel black-level subtraction with negative-noise pedestal preservation,
 * applies optional hardware Lens Shading Correction (flat-field), removes isolated
 * single-pixel sensor hot/dead pixels directly in the Bayer plane, and performs
 * Edge-Aware Bayer demosaicing to linear CV_32FC3 (BGR order, pedestal-shifted).
 *   cfaPattern: 0 = RGGB, 1 = GRBG, 2 = GBRG, 3 = BGGR
 */
cv::Mat loadAndDemosaicRaw16(
    const std::string& rawPath,
    int width,
    int height,
    int cfaPattern,
    const float blackLevel[4],
    float whiteLevel,
    const LensShadingGrid& shading = {},
    const MasterDark* masterDark = nullptr,
    const MasterFlat* masterFlat = nullptr
);

/**
 * Fast probe for automatic flat-frame exposure targeting: returns central 25%x25% median
 * normalized linear signal [0..1] and fraction of saturated pixels (>= 98.5% whiteLevel).
 */
bool measureRawFlatExposure(
    const std::string& rawPath,
    int width,
    int height,
    const float blackLevel[4],
    float whiteLevel,
    float& outCenterMedianNorm,
    float& outSaturatedPct
);

/**
 * Builds a per-Bayer-channel center-normalized Master Flat gain map (CV_16UC1 scaled by
 * kFlatGainScaleU16) from N packed RAW16 flat frames using strip-streamed per-pixel median.
 */
bool buildMasterFlatGain16(
    const std::vector<std::string>& flatPaths,
    int width,
    int height,
    const std::vector<std::array<float, 4>>& frameBlackLevels,
    const std::vector<float>& frameWhiteLevels,
    const std::string& outPath,
    FlatBuildMetrics& outMetrics,
    std::string& errorMessage
);

/**
 * Builds a master dark (per-pixel median) from N packed RAW16 dark frames of identical size,
 * streaming horizontal strips so peak RAM stays bounded. Writes packed RAW16 to outPath.
 * Returns false on I/O error, size mismatch, or cancellation (see isStackCancelled()).
 */
bool buildMasterDarkRaw16(
    const std::vector<std::string>& darkPaths,
    int width,
    int height,
    const std::string& outPath,
    std::string& errorMessage
);

/**
 * Removes kRawPedestal from a stacked linear CV_32FC3 BGR image, then applies
 * highlight-safe White Balance gains (RGB order, normalized so min gain = 1.0)
 * and the 3x3 row-major wbCameraRGB -> Linear sRGB color calibration matrix.
 */
void finalizeLinearColorSpace(
    cv::Mat& bgr32f,
    const cv::Mat& validMask,
    const float wbGainsRgb[3],
    const float colorMatrixRgb[9]
);

} // namespace astro
