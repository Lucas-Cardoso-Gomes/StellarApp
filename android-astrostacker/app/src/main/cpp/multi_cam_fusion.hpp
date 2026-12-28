#pragma once

#include <functional>
#include <string>
#include <vector>

namespace astro {

struct MultiCamLayerSpec {
    std::string tiffPath;
    float focalLengthMm = 5.0f;
    float sensorWidthMm = 6.4f;
    float sensorHeightMm = 4.8f;
    int sensorOrientation = 90;
};

struct MultiCamFusionResult {
    bool success = false;
    int outWidth = 0;
    int outHeight = 0;
    int fusedLayers = 0;
    int totalInliers = 0;
    int starCount = 0;
    float medianFwhmPx = 0.0f;
    std::string errorMessage;
};

using FusionProgressFn = std::function<void(const std::string& stage, float progress, const std::string& detail)>;

/**
 * Fuses 2+ calibrated linear 16-bit TIFF layers ordered from WIDEST field-of-view (index 0,
 * e.g. 14mm Ultrawide) to NARROWEST / HIGHEST angular resolution (index N-1, e.g. 23mm Main
 * and optional Telephoto):
 *   1. Upsamples the wide-field linear base onto a super-resolved rectilinear canvas so the
 *      central high-acuity lens preserves its native pixel resolution.
 *   2. Registers each narrower lens to the wide canvas using rectilinear pinhole focal-ratio
 *      initialization + 3-tier hybrid alignment (Star Triangle RANSAC for night skies, AKAZE
 *      feature RANSAC for terrestrial/lunar/indoor scenes, and sub-pixel ECC refinement) to
 *      eliminate inter-lens parallax, principal-point offset, and rotation.
 *   3. Matches linear RGB gain, pedestal, and smooth 12x9 low-frequency vignetting/skyglow floor
 *      across the overlap zone so zero brightness or color seam is visible.
 *   4. Blends each narrower high-resolution core using a warped 2D raised-cosine (Tukey) feather
 *      mask with highlight-saturation HDR fallback, then exports 16-bit linear TIFF + stretched JPEG.
 */
MultiCamFusionResult fuseMultiCameraLinearTiffs(
    const std::vector<MultiCamLayerSpec>& layers,
    const std::string& outputTiffPath,
    const std::string& outputPreviewJpgPath,
    int stretchMode,
    const FusionProgressFn& progressCb = nullptr
);

} // namespace astro
