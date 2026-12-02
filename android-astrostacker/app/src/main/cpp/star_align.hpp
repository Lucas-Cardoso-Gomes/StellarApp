#pragma once

#include <vector>
#include <opencv2/core.hpp>

namespace astro {

struct StarCentroid {
    float x;
    float y;
    float flux;
    float peak;
};

/**
 * Detects point-source stars on a linear CV_32FC3 (BGR) image using
 * morphological background subtraction, MAD noise threshold, and
 * circularity filtering. Sorted descending by flux.
 */
std::vector<StarCentroid> detectStars(const cv::Mat& linearBgr32f, int maxStars = 80);

/**
 * Computes a 3x3 homography mapping srcStars -> dstStars using scale/rotation-invariant
 * triangle asterism matching followed by RANSAC (with partial affine fallback).
 */
bool computeHomographyTriangleRansac(
    const std::vector<StarCentroid>& srcStars,
    const std::vector<StarCentroid>& dstStars,
    int imageWidth,
    int imageHeight,
    cv::Mat& outH,
    int& outInliers
);

} // namespace astro
