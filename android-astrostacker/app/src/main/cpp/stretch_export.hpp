#pragma once

#include <string>
#include <opencv2/core.hpp>

namespace astro {

/**
 * Exports a linear CV_32FC3 BGR image [0, 1] as an uncompressed/lossless 16-bit TIFF.
 */
bool exportLinearTiff16(const cv::Mat& linearBgr32f, const std::string& tiffPath);

/**
 * Applies background neutralization, robust gray-world white balance,
 * non-linear Asinh stretch, and sRGB gamma, exporting a display JPEG preview.
 */
bool exportAutoStretchPreviewJpeg(const cv::Mat& linearBgr32f, const std::string& jpegPath, int quality = 92);

} // namespace astro
