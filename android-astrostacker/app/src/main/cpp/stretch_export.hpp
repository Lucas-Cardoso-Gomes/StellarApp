#pragma once

#include <string>
#include <opencv2/core.hpp>

namespace astro {

enum class StretchMode : int {
    AUTO = 0,
    ASTRO_SOFT = 1,
    ASTRO_DEEP = 2,
    NATURAL = 3
};

/**
 * Exports a calibrated linear CV_32FC3 BGR image [0, 1] as a lossless 16-bit TIFF.
 */
bool exportLinearTiff16(const cv::Mat& linearBgr32f, const std::string& tiffPath);

/**
 * Renders a calibrated linear CV_32FC3 BGR image into a display JPEG using either:
 *   - Clean photographic filmic curve + sRGB gamma (for well-exposed/twilight/daylight or NATURAL mode)
 *   - Smooth gradient neutralization + noise-floor-capped Lupton (2004) color-preserving Asinh
 *     stretch + luminance-masked shadow chroma denoise (for dark astro skies).
 *
 * validMask (optional CV_8UC1) excludes warped empty borders from statistics.
 */
bool exportAutoStretchPreviewJpeg(
    const cv::Mat& linearBgr32f,
    const cv::Mat& validMask,
    const std::string& jpegPath,
    int stretchMode = 0,
    int quality = 93
);

/**
 * Loads an existing 16-bit linear stacked_linear.tiff and re-exports preview_stretched.jpg
 * using the requested stretchMode without re-capturing or re-stacking.
 */
bool restretchLinearTiffToJpeg(
    const std::string& tiffPath,
    const std::string& jpegPath,
    int stretchMode = 0,
    int quality = 93
);

} // namespace astro
