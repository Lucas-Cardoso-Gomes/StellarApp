#pragma once

#include <array>
#include <functional>
#include <string>
#include <vector>
#include <opencv2/core.hpp>

namespace astro {

struct StackConfig {
    int width = 0;
    int height = 0;
    int cfaPattern = 0;
    float blackLevel[4] = {0.0f, 0.0f, 0.0f, 0.0f};
    float whiteLevel = 65535.0f;
    float sigmaKappa = 2.5f;
    int sigmaIterations = 2;
    int stretchMode = 0; // 0=AUTO, 1=ASTRO_SOFT, 2=ASTRO_DEEP, 3=NATURAL

    // Daylight WB gains (RGB order, normalized so min = 1.0) and 3x3 wbCameraRGB -> Linear sRGB
    float wbGainsRgb[3] = {1.0f, 1.0f, 1.0f};
    float colorMatrixRgb[9] = {
        1.0f, 0.0f, 0.0f,
        0.0f, 1.0f, 0.0f,
        0.0f, 0.0f, 1.0f
    };

    // Optional per-frame dynamic black/white levels (size == nFrames when supplied)
    std::vector<std::array<float, 4>> frameBlackLevels;
    std::vector<float> frameWhiteLevels;

    // Optional hardware Lens Shading Correction Map (rows * cols * 4 in [R, Geven, Godd, B])
    std::vector<float> lensShadingMap;
    int lensShadingCols = 0;
    int lensShadingRows = 0;

    // Optional master dark frame (packed RAW16) subtracted before hot-pixel filtering
    std::string masterDarkPath;
    float masterDarkBlackLevel[4] = {0.0f, 0.0f, 0.0f, 0.0f};
    bool hasMasterDark = false;

    // Optional master flat gain map (packed CV_16UC1 scaled by kFlatGainScaleU16)
    std::string masterFlatPath;
    bool hasMasterFlat = false;
};

struct StackResult {
    bool success = false;
    bool cancelled = false;
    int alignedFrames = 0;
    int skippedFrames = 0;
    int starCount = 0;
    float medianFwhmPx = 0.0f;
    bool darkSubtracted = false;
    bool flatApplied = false;
    std::string message;
};

using ProgressCallback = std::function<void(const std::string& stage, float progress, const std::string& detail)>;

/**
 * Aligns all rawFrames to the middle reference frame and stacks them using
 * iterative MAD/Sigma Clipping over horizontal strips streamed to disk to bound peak RAM.
 */
StackResult alignAndStackSession(
    const std::vector<std::string>& rawFramePaths,
    const std::string& workDir,
    const std::string& outputTiffPath,
    const std::string& outputPreviewJpgPath,
    const StackConfig& config,
    const ProgressCallback& progressCb
);

} // namespace astro
