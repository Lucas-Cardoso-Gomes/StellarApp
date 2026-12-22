#pragma once

#include <vector>
#include <opencv2/core.hpp>

namespace astro {

struct StarCentroid {
    float x;
    float y;
    float flux;
    float peak;
    float fwhmPx = 0.0f;
};

/** Computes median FWHM (in pixels) across detected stars (0.0f if none). */
float computeMedianFwhm(const std::vector<StarCentroid>& stars);

/**
 * Detects point-source stars on a linear CV_32FC3 (BGR) image using
 * morphological background subtraction, mild noise pre-smoothing,
 * MAD noise threshold, and circularity filtering. Sorted descending by flux.
 */
std::vector<StarCentroid> detectStars(const cv::Mat& linearBgr32f, int maxStars = 80);

/**
 * Computes a 3x3 transform mapping srcStars -> dstStars using scale/rotation-invariant
 * triangle asterism matching followed by RANSAC similarity (preferred) or bounded homography.
 */
bool computeHomographyTriangleRansac(
    const std::vector<StarCentroid>& srcStars,
    const std::vector<StarCentroid>& dstStars,
    int imageWidth,
    int imageHeight,
    cv::Mat& outH,
    int& outInliers
);

/**
 * Prepares a compact (~512px max side) CV_32FC1 luminance proxy for fallback
 * phase-correlation alignment on non-starfield targets (e.g. twilight, landscape, test scenes).
 */
cv::Mat buildAlignmentProxy(const cv::Mat& linearBgr32f);

/**
 * Fallback translation alignment via Hann-windowed phase correlation verified with ZNCC.
 * Returns true only when the shift is small (< 5% of frame) and ZNCC >= 0.72.
 */
bool computeTranslationFallback(
    const cv::Mat& srcProxy32f,
    const cv::Mat& dstProxy32f,
    int fullWidth,
    int fullHeight,
    cv::Mat& outH
);

} // namespace astro
