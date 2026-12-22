#include "star_align.hpp"
#include "raw_demosaic.hpp"

#include <algorithm>
#include <cmath>
#include <vector>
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

                struct Edge { float len; int opp; };
                Edge edges[3] = {{dBC, a}, {dCA, b}, {dAB, c}};
                std::sort(edges, edges + 3, [](const Edge& u, const Edge& v) {
                    return u.len < v.len;
                });

                const float dMin = edges[0].len;
                const float dMid = edges[1].len;
                const float dMax = edges[2].len;
                if (dMax < 25.0f || dMin < 8.0f) continue;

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
    if (!std::isfinite(h22) || std::abs(h22) < 1e-9) return false;
    H64 /= h22;

    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) {
            if (!std::isfinite(H64.at<double>(r, c))) return false;
        }
    }

    // Strict perspective guard: on a 4000px frame, 5e-5 bounds projective denominator drift to <= 20%
    const double p0 = std::abs(H64.at<double>(2, 0));
    const double p1 = std::abs(H64.at<double>(2, 1));
    if (p0 > 5e-5 || p1 > 5e-5) return false;

    const double a = H64.at<double>(0, 0);
    const double b = H64.at<double>(0, 1);
    const double c = H64.at<double>(1, 0);
    const double d = H64.at<double>(1, 1);
    const double det = a * d - b * c;
    if (det <= 0.0) return false;

    const double scale = std::sqrt(det);
    if (scale < 0.95 || scale > 1.05) return false;

    // Verify all 4 image corners remain well-behaved and non-inverted
    const std::vector<cv::Point2f> cornersIn = {
        cv::Point2f(0.0f, 0.0f),
        cv::Point2f(static_cast<float>(width), 0.0f),
        cv::Point2f(static_cast<float>(width), static_cast<float>(height)),
        cv::Point2f(0.0f, static_cast<float>(height))
    };
    std::vector<cv::Point2f> cornersOut;
    cv::perspectiveTransform(cornersIn, cornersOut, H64);

    const float maxShift = 0.35f * static_cast<float>(std::max(width, height));
    for (int i = 0; i < 4; ++i) {
        if (!std::isfinite(cornersOut[i].x) || !std::isfinite(cornersOut[i].y)) return false;
        const float dx = cornersOut[i].x - cornersIn[i].x;
        const float dy = cornersOut[i].y - cornersIn[i].y;
        if (std::hypot(dx, dy) > maxShift) return false;
    }

    // Signed area of transformed quad must remain close to original area
    double area = 0.0;
    for (int i = 0; i < 4; ++i) {
        const auto& pA = cornersOut[i];
        const auto& pB = cornersOut[(i + 1) % 4];
        area += static_cast<double>(pA.x) * pB.y - static_cast<double>(pB.x) * pA.y;
    }
    area *= 0.5;
    const double origArea = static_cast<double>(width) * static_cast<double>(height);
    if (area < origArea * 0.85 || area > origArea * 1.15) return false;

    return true;
}

double computeInlierRmsError(
    const std::vector<cv::Point2f>& srcPts,
    const std::vector<cv::Point2f>& dstPts,
    const cv::Mat& H,
    const cv::Mat& mask
) {
    if (H.empty() || mask.empty()) return 1e9;
    std::vector<cv::Point2f> proj;
    cv::perspectiveTransform(srcPts, proj, H);
    double sumSq = 0.0;
    int count = 0;
    for (size_t i = 0; i < srcPts.size(); ++i) {
        if (mask.at<uint8_t>(static_cast<int>(i), 0) != 0) {
            const double dx = proj[i].x - dstPts[i].x;
            const double dy = proj[i].y - dstPts[i].y;
            sumSq += dx * dx + dy * dy;
            ++count;
        }
    }
    return (count > 0) ? std::sqrt(sumSq / count) : 1e9;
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

    // Mild Gaussian pre-filter suppresses residual pixel noise while boosting multi-pixel star SNR
    cv::Mat detectMap;
    cv::GaussianBlur(residual, detectMap, cv::Size(3, 3), 0.8);

    // Robust MAD sky noise estimate on smoothed map
    const float med = computeQuantileSampled(detectMap, 0.5f, 4);
    cv::Mat absDev = cv::abs(detectMap - med);
    const float mad = computeQuantileSampled(absDev, 0.5f, 4);
    absDev.release();
    const float sigma = std::max(1.4826f * mad, 1e-5f);
    const float thresh = med + std::max(5.5f * sigma, 3.0e-4f);

    cv::Mat binary;
    cv::threshold(detectMap, binary, thresh, 255.0, cv::THRESH_BINARY);
    binary.convertTo(binary, CV_8UC1);
    detectMap.release();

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

        // Reject tiny noise specks, giant clouds/buildings, and elongated airplane trails
        if (area < 5 || area > 650) continue;
        if (x0 <= 3 || y0 <= 3 || x0 + bw >= w - 3 || y0 + bh >= h - 3) continue;
        const float aspect = static_cast<float>(std::max(bw, bh)) / std::max(1, std::min(bw, bh));
        if (aspect > 2.2f) continue;

        const float bboxFill = static_cast<float>(area) / std::max(1, bw * bh);
        if (bboxFill < 0.38f) continue;

        // Flux-weighted subpixel centroid and second-moment FWHM within bounding box
        double sumFlux = 0.0;
        double sumX = 0.0;
        double sumY = 0.0;
        double sumX2 = 0.0;
        double sumY2 = 0.0;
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
                    sumX2 += static_cast<double>(xx) * static_cast<double>(xx) * val;
                    sumY2 += static_cast<double>(yy) * static_cast<double>(yy) * val;
                    if (val > peak) peak = val;
                }
            }
        }
        if (sumFlux <= 0.0) continue;

        const double cx = sumX / sumFlux;
        const double cy = sumY / sumFlux;
        const double varX = std::max(0.0, sumX2 / sumFlux - cx * cx);
        const double varY = std::max(0.0, sumY2 / sumFlux - cy * cy);
        const double sigmaR = std::sqrt(0.5 * (varX + varY));
        const float fwhm = std::isfinite(sigmaR) && sigmaR > 0.0
            ? std::clamp(static_cast<float>(2.354820045 * sigmaR), 0.8f, 40.0f)
            : 0.0f;

        result.push_back(StarCentroid{
            static_cast<float>(cx),
            static_cast<float>(cy),
            static_cast<float>(sumFlux),
            peak,
            fwhm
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

float computeMedianFwhm(const std::vector<StarCentroid>& stars) {
    std::vector<float> vals;
    vals.reserve(stars.size());
    for (const auto& s : stars) {
        if (std::isfinite(s.fwhmPx) && s.fwhmPx > 0.0f) {
            vals.push_back(s.fwhmPx);
        }
    }
    if (vals.empty()) return 0.0f;
    const size_t mid = vals.size() / 2;
    std::nth_element(vals.begin(), vals.begin() + mid, vals.end());
    float med = vals[mid];
    if ((vals.size() & 1U) == 0U && vals.size() >= 2) {
        const float lower = *std::max_element(vals.begin(), vals.begin() + mid);
        med = 0.5f * (med + lower);
    }
    return med;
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

    constexpr float tol = 0.015f;
    size_t triIter = 0;
    for (const auto& st : srcTris) {
        if ((++triIter & 63U) == 0U && isStackCancelled()) return false;
        for (const auto& dt : dstTris) {
            if (st.sign != dt.sign) continue;
            if (std::abs(st.r1 - dt.r1) > tol || std::abs(st.r2 - dt.r2) > tol) continue;
            const float scaleRatio = st.dMax / dt.dMax;
            if (scaleRatio < 0.94f || scaleRatio > 1.06f) continue;

            voteMatrix[st.i * nDst + dt.i] += 1;
            voteMatrix[st.j * nDst + dt.j] += 1;
            voteMatrix[st.k * nDst + dt.k] += 1;
        }
    }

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

    if (srcPts.size() < 5) {
        return false;
    }

    // 1. Prefer 4-DOF similarity transform (rotation + translation + uniform scale):
    //    physically matches tripod sky drift and never warps image corners.
    cv::Mat affInliers;
    cv::Mat A = cv::estimateAffinePartial2D(srcPts, dstPts, affInliers, cv::RANSAC, 2.5, 2000, 0.995);
    cv::Mat simH;
    int simInliers = 0;
    double simRms = 1e9;
    if (!A.empty()) {
        simH = cv::Mat::eye(3, 3, CV_64F);
        A.copyTo(simH(cv::Rect(0, 0, 3, 2)));
        for (int i = 0; i < affInliers.rows; ++i) {
            if (affInliers.at<uint8_t>(i, 0) != 0) ++simInliers;
        }
        if (simInliers >= 5 && isValidHomography(simH, imageWidth, imageHeight)) {
            simRms = computeInlierRmsError(srcPts, dstPts, simH, affInliers);
        } else {
            simH.release();
            simInliers = 0;
        }
    }

    // 2. Optionally upgrade to bounded 8-DOF homography only if many inliers improve alignment
    cv::Mat bestH = simH;
    int bestInliers = simInliers;
    if (srcPts.size() >= 12 && (simH.empty() || simRms > 1.35)) {
        cv::Mat homInliers;
        cv::Mat H = cv::findHomography(srcPts, dstPts, cv::RANSAC, 2.5, homInliers, 2000, 0.995);
        int hInliers = 0;
        if (!homInliers.empty()) {
            for (int i = 0; i < homInliers.rows; ++i) {
                if (homInliers.at<uint8_t>(i, 0) != 0) ++hInliers;
            }
        }
        if (!H.empty() && hInliers >= 12 && isValidHomography(H, imageWidth, imageHeight)) {
            const double hRms = computeInlierRmsError(srcPts, dstPts, H, homInliers);
            if (bestH.empty() || (hInliers >= simInliers + 2 && hRms < simRms * 0.85)) {
                bestH = H;
                bestInliers = hInliers;
            }
        }
    }

    if (bestH.empty() || bestInliers < 5) {
        return false;
    }

    outH = bestH;
    outInliers = bestInliers;
    LOGI("Triangle+RANSAC aligned %d inliers from %zu candidates", bestInliers, srcPts.size());
    return true;
}

cv::Mat buildAlignmentProxy(const cv::Mat& linearBgr32f) {
    if (linearBgr32f.empty()) return {};
    cv::Mat gray;
    cv::cvtColor(linearBgr32f, gray, cv::COLOR_BGR2GRAY);
    const int longSide = std::max(gray.cols, gray.rows);
    const double scale = (longSide > 512) ? (512.0 / static_cast<double>(longSide)) : 1.0;
    cv::Mat proxy;
    if (scale < 0.99) {
        cv::resize(gray, proxy, cv::Size(), scale, scale, cv::INTER_AREA);
    } else {
        proxy = gray;
    }
    return proxy;
}

bool computeTranslationFallback(
    const cv::Mat& srcProxy32f,
    const cv::Mat& dstProxy32f,
    int fullWidth,
    int fullHeight,
    cv::Mat& outH
) {
    if (srcProxy32f.empty() || dstProxy32f.empty() || srcProxy32f.size() != dstProxy32f.size()) {
        return false;
    }

    cv::Scalar meanSrc, stdSrc, meanDst, stdDst;
    cv::meanStdDev(srcProxy32f, meanSrc, stdSrc);
    cv::meanStdDev(dstProxy32f, meanDst, stdDst);
    if (stdSrc[0] < 1e-4 || stdDst[0] < 1e-4) {
        return false;
    }

    cv::Mat srcZero = srcProxy32f - meanSrc[0];
    cv::Mat dstZero = dstProxy32f - meanDst[0];

    cv::Mat hann;
    cv::createHanningWindow(hann, srcProxy32f.size(), CV_32F);
    double response = 0.0;
    const cv::Point2d shift = cv::phaseCorrelate(srcZero, dstZero, hann, &response);

    if (!std::isfinite(shift.x) || !std::isfinite(shift.y)) return false;

    const double maxShiftX = srcProxy32f.cols * 0.05;
    const double maxShiftY = srcProxy32f.rows * 0.05;
    if (std::abs(shift.x) > maxShiftX || std::abs(shift.y) > maxShiftY) {
        return false;
    }

    // Verify shift quality via zero-mean normalized cross-correlation (ZNCC) on central overlap
    cv::Mat M = (cv::Mat_<double>(2, 3) << 1.0, 0.0, shift.x, 0.0, 1.0, shift.y);
    cv::Mat shifted;
    cv::warpAffine(srcProxy32f, shifted, M, srcProxy32f.size(), cv::INTER_LINEAR, cv::BORDER_REPLICATE);

    const int marginX = std::max(8, static_cast<int>(std::ceil(std::abs(shift.x))) + 4);
    const int marginY = std::max(8, static_cast<int>(std::ceil(std::abs(shift.y))) + 4);
    if (marginX * 2 >= srcProxy32f.cols || marginY * 2 >= srcProxy32f.rows) {
        return false;
    }
    const cv::Rect roi(marginX, marginY, srcProxy32f.cols - 2 * marginX, srcProxy32f.rows - 2 * marginY);
    cv::Mat a = shifted(roi);
    cv::Mat b = dstProxy32f(roi);

    cv::Scalar mA, sA, mB, sB;
    cv::meanStdDev(a, mA, sA);
    cv::meanStdDev(b, mB, sB);
    if (sA[0] < 1e-5 || sB[0] < 1e-5) return false;

    cv::Mat prod = (a - mA[0]).mul(b - mB[0]);
    const double zncc = cv::mean(prod)[0] / (sA[0] * sB[0]);
    if (zncc < 0.72) {
        LOGI("Phase-correlation fallback rejected (zncc=%.3f, shift=%.2f,%.2f)", zncc, shift.x, shift.y);
        return false;
    }

    const double scaleX = static_cast<double>(fullWidth) / static_cast<double>(srcProxy32f.cols);
    const double scaleY = static_cast<double>(fullHeight) / static_cast<double>(srcProxy32f.rows);

    outH = cv::Mat::eye(3, 3, CV_64F);
    outH.at<double>(0, 2) = shift.x * scaleX;
    outH.at<double>(1, 2) = shift.y * scaleY;
    LOGI("Phase-correlation fallback aligned (zncc=%.3f, fullShift=%.1f,%.1f)",
         zncc, shift.x * scaleX, shift.y * scaleY);
    return true;
}

} // namespace astro
