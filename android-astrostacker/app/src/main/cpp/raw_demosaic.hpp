#pragma once

#include <cstdint>
#include <string>
#include <opencv2/core.hpp>

namespace astro {

/**
 * Small linear pedestal preserved through 16-bit demosaic, warp, and stacking
 * so negative Gaussian read-noise fluctuations are not rectified to zero before
 * frame averaging. Subtracted cleanly after stacking.
 */
constexpr float kRawPedestalU16 = 1024.0f;
constexpr float kRawPedestal = kRawPedestalU16 / 65535.0f;

struct LensShadingGrid {
    const float* gains = nullptr; // rows * cols * 4 in Android [R, Geven, Godd, B] order
    int cols = 0;
    int rows = 0;

    bool valid() const {
        return gains != nullptr && cols >= 2 && rows >= 2;
    }
};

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
    const LensShadingGrid& shading = {}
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
