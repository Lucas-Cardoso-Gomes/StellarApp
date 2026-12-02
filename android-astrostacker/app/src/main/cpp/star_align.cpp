#include "star_align.hpp"

#include <algorithm>
#include <cmath>
#include <unordered_map>
#include <android/log.h>
#include <opencv2/calib3d.hpp>
#include <opencv2/imgproc.hpp>

#define LOG_TAG "AstroStarAlign"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace astro {

namespace {

float computeQuantileSampled(const cv::Mat& singleChannel32f, float quantile, int stride = 4) {
    std::vector<float> samples;
    samples.reserve((singleChannel32f.rows / stride + 1) * (singleChannel32f.cols / stride + 1));
    for (int y = 0; y < singleChannel32f.rows; y += stride) {
        const float* ptr = singleChannel32f.ptr<float>(y);
        for (int x = 0; x < singleChannel32f.cols; x += stride) {
            samples.push_back(ptr[x]);
        }
    }
    if (samples.empty()) return 0.0f;
    size_t idx = static_cast<size_t>(std::clamp(quantile, 0.0f, 1.0f) * (samples.size() - 1));
    std::nth_element(samples.begin(), samples.begin() + idx, samples.end());
    return samples[idx];
}

struct TriangleFeature {
    int i;
    int j;
    int k;
    float r1; // d_mid / d_max
    float r2; // d_min / d_max
    float dMax;
    int sign; // handedness (+1 or -1)
};

std::vector<TriangleFeature> buildTriangles(const std::vector<StarCentroid>& stars, int maxUse) {
    const int n = std::min(static_cast<int>(stars.size()), maxUse);
    std::vector<TriangleFeature> tris;
    if (n < 3) return tris;

    tris.reserve(static_cast<size_t>(n) * (n - 1) * (n - 2) / 6);
    for (int a = 0; a < n; ++a) {
        for (int b = a + 1; b < n; ++b) {
            for (int c = b + 1; c < n; ++c) {
                const float dxAB = stars[b].x - stars[a].x;
                const float dyAB = stars[b].y - stars[a].y;
                const float dxBC = stars[c].x - stars[b].x;
                const float dyBC = stars[c].y - stars[b].y;
                const float dxCA = stars[a].x - stars[c].x;
                const float dyCA = stars[a].y - stars[c].y;

                const float dAB = std::hypot(dxAB, dyAB);
                const float dBC = std::hypot(dxBC, dyBC);
                const float dCA = std::hypot(dxCA, dyCA);

                // Opposite vertex for each side:
                // dBC opposite a, dCA opposite b, dAB opposite c
                struct Edge { float len; int opp; };
                Edge edges[3] = {{dBC, a}, {dCA, b}, {dAB, c}};
                std::sort(edges, edges + 3, [](const Edge& u, const Edge& v) {
                    return u.len < v.len;
                });

                const float dMin = edges[0].len;
                const float dMid = edges[1].len;
                const float dMax = edges[2].len;
                if (dMax < 25.0f || dMin < 8.0f) continue;

                // Canonical vertex order: v0 opposite shortest, v1 opposite middle, v2 opposite longest
                const int v0 = edges[0].opp;
                const int v1 = edges[1].opp;
                const int v2 = edges[2].opp;

                const float cross = (stars[v1].x - stars[v0].x) * (stars[v2].y - stars[v0].y) -
                                    (stars[v1].y - stars[v0].y) * (stars[v2].x - stars[v0].x);
                if (std::abs(cross) < 25.0f) continue;

                tris.push_back(TriangleFeature{
                    v0, v1, v2,
                    dMid / dMax,
                    dMin / dMax,
                    dMax,
                    (cross >= 0.0f) ? 1 : -1
                });
            }
        }
    }
    return tris;
}

bool isValidHomography(const cv::Mat& H, int width, int height) {
    if (H.empty() || H.rows != 3 || H.cols != 3) return false;
    cv::Mat H64;
    H.convertTo(H64, CV_64F);

    const double h22 = H64.at<double>(2, 2);
    if (std::abs(h22) < 1e-9) return false;
    H64 /= h22;

    // Reject extreme perspective distortion or scale drift between handheld/tripod exposures
    const double p0 = std::abs(H64.at<double>(2, 0));
    const double p1 = std::abs(H64.at<double>(2, 1));
    if (p0 > 1e-3 || p1 > 1e-3) return false;

    const double a = H64.at<double>(0, 0);
    const double b = H64.at<double>(0, 1);
    const double c = H64.at<double>(1, 0);
    const double d = H64.at<double>(1, 1);
    const double det = a * d - b * c;
    if (det <= 0.0) return false;

    const double scale = std::sqrt(det);
    if (scale < 0.90 || scale > 1.10) return false;

    // Center point should remain reasonably within image bounds
    std::vector<cv::Point2f> centerIn = {cv::Point2f(width * 0.5f, height * 0.5f)};
    std::vector<cv::Point2f> centerOut;
    cv::perspectiveTransform(centerIn, centerOut, H64);
    if (centerOut[0].x < -width * 0.5f || centerOut[0].x > width * 1.5f ||
        centerOut[0].y < -height * 0.5f || centerOut[0].y > height * 1.5f) {
        return false;
    }
    return true;
}

} // namespace

std::vector<StarCentroid> detectStars(const cv::Mat& linearBgr32f, int maxStars) {
    std::vector<StarCentroid> result;
    if (linearBgr32f.empty()) return result;

    // Rec.709 luminance
    cv::Mat gray;
    cv::cvtColor(linearBgr32f, gray, cv::COLOR_BGR2GRAY);

    // Smooth sky background estimation at 1/4 resolution
    cv::Mat small;
    cv::resize(gray, small, cv::Size(), 0.25, 0.25, cv::INTER_AREA);
    cv::Mat kernel = cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(9, 9));
    cv::Mat opened;
    cv::morphologyEx(small, opened, cv::MORPH_OPEN, kernel);
    cv::GaussianBlur(opened, opened, cv::Size(21, 21), 6.0);

    cv::Mat background;
    cv::resize(opened, background, gray.size(), 0, 0, cv::INTER_LINEAR);

    cv::Mat residual = gray - background;
    gray.release();
    background.release();

    // Robust MAD sky noise estimate
    const float med = computeQuantileSampled(residual, 0.5f, 4);
    cv::Mat absDev = cv::abs(residual - med);
    const float mad = computeQuantileSampled(absDev, 0.5f, 4);
    absDev.release();
    const float sigma = std::max(1.4826f * mad, 1e-5f);
    const float thresh = med + std::max(5.0f * sigma, 2.0e-4f);

    cv::Mat binary;
    cv::threshold(residual, binary, thresh, 255.0, cv::THRESH_BINARY);
    binary.convertTo(binary, CV_8UC1);

    cv::Mat labels, stats, centroids;
    const int numLabels = cv::connectedComponentsWithStats(binary, labels, stats, centroids, 8, CV_32S);
    binary.release();

    result.reserve(std::min(numLabels, 256));
    const int w = residual.cols;
    const int h = residual.rows;

    for (int lbl = 1; lbl < numLabels; ++lbl) {
        const int x0 = stats.at<int>(lbl, cv::CC_STAT_LEFT);
        const int y0 = stats.at<int>(lbl, cv::CC_STAT_TOP);
        const int bw = stats.at<int>(lbl, cv::CC_STAT_WIDTH);
        const int bh = stats.at<int>(lbl, cv::CC_STAT_HEIGHT);
        const int area = stats.at<int>(lbl, cv::CC_STAT_AREA);

        // Reject single-pixel hot pixels, giant clouds/buildings, and elongated airplane trails
        if (area < 4 || area > 650) continue;
        if (x0 <= 2 || y0 <= 2 || x0 + bw >= w - 2 || y0 + bh >= h - 2) continue;
        const float aspect = static_cast<float>(std::max(bw, bh)) / std::max(1, std::min(bw, bh));
        if (aspect > 2.2f) continue;

        const float bboxFill = static_cast<float>(area) / std::max(1, bw * bh);
        if (bboxFill < 0.35f) continue; // circular disk fills ~0.785 of bounding box

        // Flux-weighted subpixel centroid within bounding box
        double sumFlux = 0.0;
        double sumX = 0.0;
        double sumY = 0.0;
        float peak = 0.0f;
        for (int yy = y0; yy < y0 + bh; ++yy) {
            const int* lRow = labels.ptr<int>(yy);
            const float* rRow = residual.ptr<float>(yy);
            for (int xx = x0; xx < x0 + bw; ++xx) {
                if (lRow[xx] == lbl) {
                    const float val = std::max(0.0f, rRow[xx] - med);
                    sumFlux += val;
                    sumX += static_cast<double>(xx) * val;
                    sumY += static_cast<double>(yy) * val;
                    if (val > peak) peak = val;
                }
            }
        }
        if (sumFlux <= 0.0) continue;

        result.push_back(StarCentroid{
            static_cast<float>(sumX / sumFlux),
            static_cast<float>(sumY / sumFlux),
            static_cast<float>(sumFlux),
            peak
        });
    }

    std::sort(result.begin(), result.end(), [](const StarCentroid& a, const StarCentroid& b) {
        return a.flux > b.flux;
    });
    if (static_cast<int>(result.size()) > maxStars) {
        result.resize(maxStars);
    }
    return result;
}

bool computeHomographyTriangleRansac(
    const std::vector<StarCentroid>& srcStars,
    const std::vector<StarCentroid>& dstStars,
    int imageWidth,
    int imageHeight,
    cv::Mat& outH,
    int& outInliers
) {
    outInliers = 0;
    if (srcStars.size() < 6 || dstStars.size() < 6) {
        return false;
    }

    const int useCount = 32;
    const auto srcTris = buildTriangles(srcStars, useCount);
    const auto dstTris = buildTriangles(dstStars, useCount);
    if (srcTris.empty() || dstTris.empty()) {
        return false;
    }

    const int nSrc = std::min(static_cast<int>(srcStars.size()), useCount);
    const int nDst = std::min(static_cast<int>(dstStars.size()), useCount);
    std::vector<int> voteMatrix(static_cast<size_t>(nSrc) * nDst, 0);

    // Match scale/rotation-invariant triangles with 1.5% ratio tolerance
    constexpr float tol = 0.015f;
    for (const auto& st : srcTris) {
        for (const auto& dt : dstTris) {
            if (st.sign != dt.sign) continue;
            if (std::abs(st.r1 - dt.r1) > tol || std::abs(st.r2 - dt.r2) > tol) continue;
            const float scaleRatio = st.dMax / dt.dMax;
            if (scaleRatio < 0.92f || scaleRatio > 1.08f) continue;

            voteMatrix[st.i * nDst + dt.i] += 1;
            voteMatrix[st.j * nDst + dt.j] += 1;
            voteMatrix[st.k * nDst + dt.k] += 1;
        }
    }

    // Extract top unique correspondence pairs
    std::vector<cv::Point2f> srcPts;
    std::vector<cv::Point2f> dstPts;
    std::vector<bool> dstUsed(nDst, false);

    for (int s = 0; s < nSrc; ++s) {
        int bestD = -1;
        int bestVotes = 1; // require >= 2 triangle votes
        for (int d = 0; d < nDst; ++d) {
            const int v = voteMatrix[s * nDst + d];
            if (v > bestVotes) {
                bestVotes = v;
                bestD = d;
            }
        }
        if (bestD >= 0 && !dstUsed[bestD]) {
            dstUsed[bestD] = true;
            srcPts.emplace_back(srcStars[s].x, srcStars[s].y);
            dstPts.emplace_back(dstStars[bestD].x, dstStars[bestD].y);
        }
    }

    if (srcPts.size() < 6) {
        return false;
    }

    cv::Mat inlierMask;
    cv::Mat H = cv::findHomography(srcPts, dstPts, cv::RANSAC, 3.0, inlierMask, 2000, 0.995);

    int inliers = 0;
    if (!inlierMask.empty()) {
        for (int i = 0; i < inlierMask.rows; ++i) {
            if (inlierMask.at<uint8_t>(i, 0) != 0) ++inliers;
        }
    }

    // Fallback to similarity/partial affine if perspective homography is unstable
    if (H.empty() || !isValidHomography(H, imageWidth, imageHeight) || inliers < 6) {
        cv::Mat affInliers;
        cv::Mat A = cv::estimateAffinePartial2D(srcPts, dstPts, affInliers, cv::RANSAC, 3.0, 2000, 0.995);
        if (A.empty()) return false;

        H = cv::Mat::eye(3, 3, CV_64F);
        A.copyTo(H(cv::Rect(0, 0, 3, 2)));
        inliers = 0;
        if (!affInliers.empty()) {
            for (int i = 0; i < affInliers.rows; ++i) {
                if (affInliers.at<uint8_t>(i, 0) != 0) ++inliers;
            }
        }
        if (!isValidHomography(H, imageWidth, imageHeight) || inliers < 5) {
            return false;
        }
    }

    outH = H;
    outInliers = inliers;
    LOGI("Triangle+RANSAC matched %d inliers from %zu candidates", inliers, srcPts.size());
    return true;
}

} // namespace astro
