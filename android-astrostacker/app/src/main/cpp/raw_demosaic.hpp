#pragma once

#include <cstdint>
#include <string>
#include <opencv2/core.hpp>

namespace astro {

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
 * Loads a packed 16-bit RAW Bayer file, applies per-channel black-level subtraction
 * and white-level normalization according to Android CFA arrangement:
 *   0 = RGGB, 1 = GRBG, 2 = GBRG, 3 = BGGR
 * Demosaics to linear CV_32FC3 (BGR order, normalized [0.0f, 1.0f]).
 */
cv::Mat loadAndDemosaicRaw16(
    const std::string& rawPath,
    int width,
    int height,
    int cfaPattern,
    const float blackLevel[4],
    float whiteLevel
);

} // namespace astro
