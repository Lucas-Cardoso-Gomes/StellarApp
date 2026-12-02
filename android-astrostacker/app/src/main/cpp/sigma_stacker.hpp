#pragma once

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
};

struct StackResult {
    bool success = false;
    int alignedFrames = 0;
    int skippedFrames = 0;
    std::string message;
};

using ProgressCallback = std::function<void(const std::string& stage, float progress, const std::string& detail)>;

/**
 * Aligns all rawFrames to the middle reference frame and stacks them using
 * iterative Sigma Clipping over horizontal strips streamed to disk to bound peak RAM.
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
