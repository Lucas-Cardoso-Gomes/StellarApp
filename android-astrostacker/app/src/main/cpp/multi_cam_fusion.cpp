#include "multi_cam_fusion.hpp"

#include "raw_demosaic.hpp"
#include "star_align.hpp"
#include "stretch_export.hpp"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <vector>
#include <android/log.h>
#include <opencv2/calib3d.hpp>
#include <opencv2/core.hpp>
#include <opencv2/features2d.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>
#include <opencv2/video/tracking.hpp>

#define LOG_TAG "AstroMultiCamFusion"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace astro {

namespace {

constexpr float kPi = 3.14159265358979323846f;

float percentileInPlace(std::vector<float>& vals, float q) {
    if (vals.empty()) return 0.0f;
    const size_t idx = static_cast<size_t>(
        std::clamp(q, 0.0f, 1.0f) * static_cast<float>(vals.size() - 1)
    );
    std::nth_element(vals.begin(), vals.begin() + idx, vals.end());
    return vals[idx];
}

cv::Mat loadLinearTiffAsFloat32(const std::string& path) {
    cv::Mat img = cv::imread(path, cv::IMREAD_UNCHANGED);
    if (img.empty()) return {};
    if (img.channels() == 1) {
        cv::cvtColor(img, img, cv::COLOR_GRAY2BGR);
    } else if (img.channels() == 4) {
        cv::cvtColor(img, img, cv::COLOR_BGRA2BGR);
    }
    cv::Mat out32f;
    if (img.depth() == CV_16U) {
        img.convertTo(out32f, CV_32FC3, 1.0 / 65535.0);
    } else if (img.depth() == CV_8U) {
        img.convertTo(out32f, CV_32FC3, 1.0 / 255.0);
    } else if (img.depth() == CV_32F) {
        out32f = img;
    } else {
        img.convertTo(out32f, CV_32FC3);
    }
    return out32f;
}

/**
 * Converts a linear float32 BGR image to a local-contrast-normalized 8-bit grayscale proxy
 * suitable for both low-light star/horizon scenes and daytime/indoor scenes.
 */
cv::Mat buildLogFeatureGray8(const cv::Mat& bgr32f) {
    cv::Mat lum(bgr32f.rows, bgr32f.cols, CV_32FC1);
    for (int y = 0; y < bgr32f.rows; ++y) {
        const cv::Vec3f* src = bgr32f.ptr<cv::Vec3f>(y);
        float* dst = lum.ptr<float>(y);
        for (int x = 0; x < bgr32f.cols; ++x) {
            const float l = 0.114f * src[x][0] + 0.587f * src[x][1] + 0.299f * src[x][2];
            dst[x] = std::log1pf(std::max(0.0f, l) * 64.0f);
        }
    }

    std::vector<float> samples;
    const int step = std::max(1, std::min(lum.rows, lum.cols) / 96);
    samples.reserve((lum.rows / step + 1) * (lum.cols / step + 1));
    for (int y = 0; y < lum.rows; y += step) {
        const float* row = lum.ptr<float>(y);
        for (int x = 0; x < lum.cols; x += step) {
            samples.push_back(row[x]);
        }
    }
    const float lo = percentileInPlace(samples, 0.02f);
    const float hi = std::max(lo + 1e-4f, percentileInPlace(samples, 0.995f));
    const float invSpan = 255.0f / (hi - lo);

    cv::Mat gray8(lum.rows, lum.cols, CV_8UC1);
    for (int y = 0; y < lum.rows; ++y) {
        const float* s = lum.ptr<float>(y);
        uint8_t* d = gray8.ptr<uint8_t>(y);
        for (int x = 0; x < lum.cols; ++x) {
            d[x] = static_cast<uint8_t>(std::clamp((s[x] - lo) * invSpan, 0.0f, 255.0f));
        }
    }

    cv::Ptr<cv::CLAHE> clahe = cv::createCLAHE(2.5, cv::Size(8, 8));
    cv::Mat enhanced;
    clahe->apply(gray8, enhanced);
    return enhanced;
}

bool isReasonableProxyCorrection(const cv::Mat& H64, int proxyW, int proxyH) {
    if (H64.empty() || H64.rows != 3 || H64.cols != 3) return false;
    cv::Mat H;
    H64.convertTo(H, CV_64F);
    const double h22 = H.at<double>(2, 2);
    if (!std::isfinite(h22) || std::abs(h22) < 1e-8) return false;
    H /= h22;

    const double a00 = H.at<double>(0, 0);
    const double a01 = H.at<double>(0, 1);
    const double a10 = H.at<double>(1, 0);
    const double a11 = H.at<double>(1, 1);
    const double tx  = H.at<double>(0, 2);
    const double ty  = H.at<double>(1, 2);
    const double p20 = H.at<double>(2, 0);
    const double p21 = H.at<double>(2, 1);

    if (!std::isfinite(a00) || !std::isfinite(a11) || !std::isfinite(tx) || !std::isfinite(ty)) {
        return false;
    }

    // Scale relative to optical focal-length prior must stay within [0.76, 1.32]
    const double det = a00 * a11 - a01 * a10;
    if (det < 0.76 * 0.76 || det > 1.32 * 1.32) return false;

    const double sx = std::hypot(a00, a10);
    const double sy = std::hypot(a01, a11);
    if (sx < 0.76 || sx > 1.32 || sy < 0.76 || sy > 1.32) return false;
    if (sx / std::max(1e-6, sy) < 0.88 || sx / std::max(1e-6, sy) > 1.14) return false;

    // Rotation between co-mounted smartphone cameras is < 8 degrees
    const double rotRad = std::atan2(a10, a00);
    if (std::abs(rotRad) > 0.16) return false;

    // Perspective keystone between co-planar smartphone cameras is minimal
    if (std::abs(p20) * proxyW > 0.06 || std::abs(p21) * proxyH > 0.06) return false;

    // Center point shift must remain within +-24% of proxy dimensions (covers close-range parallax)
    const double cx = proxyW * 0.5;
    const double cy = proxyH * 0.5;
    const double denom = p20 * cx + p21 * cy + 1.0;
    if (denom <= 0.5) return false;
    const double mappedCx = (a00 * cx + a01 * cy + tx) / denom;
    const double mappedCy = (a10 * cx + a11 * cy + ty) / denom;
    if (std::abs(mappedCx - cx) > proxyW * 0.24 || std::abs(mappedCy - cy) > proxyH * 0.24) {
        return false;
    }
    return true;
}

/**
 * Creates a 2D Tukey / raised-cosine weight mask in the narrow camera's native pixel grid
 * (1.0 in the central 76%x76% core, smoothly tapering to 0.0 over the outer 12% border).
 */
cv::Mat buildRaisedCosineMask32f(int width, int height, float featherFrac = 0.12f) {
    cv::Mat mask(height, width, CV_32FC1);
    std::vector<float> wx(width, 1.0f);
    const float fx = std::max(2.0f, width * featherFrac);
    for (int x = 0; x < width; ++x) {
        const float distEdge = static_cast<float>(std::min(x, width - 1 - x));
        if (distEdge < fx) {
            const float t = std::clamp(distEdge / fx, 0.0f, 1.0f);
            wx[x] = 0.5f - 0.5f * std::cos(kPi * t);
        }
    }

    const float fy = std::max(2.0f, height * featherFrac);
    for (int y = 0; y < height; ++y) {
        float wy = 1.0f;
        const float distEdge = static_cast<float>(std::min(y, height - 1 - y));
        if (distEdge < fy) {
            const float t = std::clamp(distEdge / fy, 0.0f, 1.0f);
            wy = 0.5f - 0.5f * std::cos(kPi * t);
        }
        float* row = mask.ptr<float>(y);
        for (int x = 0; x < width; ++x) {
            row[x] = wy * wx[x];
        }
    }
    return mask;
}

/**
 * Matches narrow-layer linear RGB photometry (gain + pedestal + smooth 12x9 low-frequency
 * vignetting/skyglow floor) to the wide canvas across their valid overlap region.
 */
void calibrateNarrowPhotometryToWide(
    cv::Mat& warpedNarrowRoi32f,
    const cv::Mat& wideRoi32f,
    const cv::Mat& warpedWeightRoi32f
) {
    const int rows = warpedNarrowRoi32f.rows;
    const int cols = warpedNarrowRoi32f.cols;
    const int step = std::max(1, std::min(rows, cols) / 140);

    std::vector<float> wSamples[3];
    std::vector<float> nSamples[3];
    std::vector<float> ratioSamples[3];
    for (int c = 0; c < 3; ++c) {
        wSamples[c].reserve(16384);
        nSamples[c].reserve(16384);
        ratioSamples[c].reserve(16384);
    }

    for (int y = 0; y < rows; y += step) {
        const cv::Vec3f* wRow = wideRoi32f.ptr<cv::Vec3f>(y);
        const cv::Vec3f* nRow = warpedNarrowRoi32f.ptr<cv::Vec3f>(y);
        const float* mRow = warpedWeightRoi32f.ptr<float>(y);
        for (int x = 0; x < cols; x += step) {
            if (mRow[x] < 0.08f) continue;
            const cv::Vec3f wv = wRow[x];
            const cv::Vec3f nv = nRow[x];
            const float maxW = std::max({wv[0], wv[1], wv[2]});
            const float maxN = std::max({nv[0], nv[1], nv[2]});
            if (maxW >= 0.90f || maxN >= 0.90f) continue;
            for (int c = 0; c < 3; ++c) {
                wSamples[c].push_back(wv[c]);
                nSamples[c].push_back(nv[c]);
                if (nv[c] > 0.015f && wv[c] > 0.015f) {
                    ratioSamples[c].push_back(wv[c] / nv[c]);
                }
            }
        }
    }

    float gain[3] = {1.0f, 1.0f, 1.0f};
    float offset[3] = {0.0f, 0.0f, 0.0f};
    for (int c = 0; c < 3; ++c) {
        if (wSamples[c].size() >= 64) {
            const float wP25 = percentileInPlace(wSamples[c], 0.25f);
            const float wMed = percentileInPlace(wSamples[c], 0.50f);
            const float wP80 = percentileInPlace(wSamples[c], 0.80f);

            const float nP25 = percentileInPlace(nSamples[c], 0.25f);
            const float nMed = percentileInPlace(nSamples[c], 0.50f);
            const float nP80 = percentileInPlace(nSamples[c], 0.80f);

            const float nSpan = nP80 - nP25;
            const float wSpan = wP80 - wP25;
            if (nSpan > 0.004f && wSpan > 0.002f) {
                gain[c] = std::clamp(wSpan / nSpan, 0.35f, 2.85f);
            } else if (ratioSamples[c].size() >= 32) {
                gain[c] = std::clamp(percentileInPlace(ratioSamples[c], 0.50f), 0.35f, 2.85f);
            }
            offset[c] = std::clamp(wMed - gain[c] * nMed, -0.20f, 0.20f);
        }
    }

    LOGI("Photometric match narrow->wide: gain=[%.3f, %.3f, %.3f], offset=[%+.4f, %+.4f, %+.4f]",
         gain[2], gain[1], gain[0], offset[2], offset[1], offset[0]);

    for (int y = 0; y < rows; ++y) {
        cv::Vec3f* nRow = warpedNarrowRoi32f.ptr<cv::Vec3f>(y);
        const float* mRow = warpedWeightRoi32f.ptr<float>(y);
        for (int x = 0; x < cols; ++x) {
            if (mRow[x] <= 1e-5f) continue;
            nRow[x][0] = std::clamp(nRow[x][0] * gain[0] + offset[0], 0.0f, 1.0f);
            nRow[x][1] = std::clamp(nRow[x][1] * gain[1] + offset[1], 0.0f, 1.0f);
            nRow[x][2] = std::clamp(nRow[x][2] * gain[2] + offset[2], 0.0f, 1.0f);
        }
    }

    // Smooth 12x9 low-frequency background/vignetting delta grid so the 12% feather zone
    // has zero skyglow or radial-falloff step even under strong Asinh stretching.
    constexpr int kGridX = 12;
    constexpr int kGridY = 9;
    cv::Mat deltaGrid(kGridY, kGridX, CV_32FC3, cv::Scalar(0, 0, 0));
    cv::Mat validGrid(kGridY, kGridX, CV_8UC1, cv::Scalar(0));

    for (int gy = 0; gy < kGridY; ++gy) {
        const int y0 = (gy * rows) / kGridY;
        const int y1 = ((gy + 1) * rows) / kGridY;
        for (int gx = 0; gx < kGridX; ++gx) {
            const int x0 = (gx * cols) / kGridX;
            const int x1 = ((gx + 1) * cols) / kGridX;
            std::vector<float> dCh[3];
            const int cStep = std::max(1, std::min(y1 - y0, x1 - x0) / 14);
            for (int y = y0; y < y1; y += cStep) {
                const cv::Vec3f* wRow = wideRoi32f.ptr<cv::Vec3f>(y);
                const cv::Vec3f* nRow = warpedNarrowRoi32f.ptr<cv::Vec3f>(y);
                const float* mRow = warpedWeightRoi32f.ptr<float>(y);
                for (int x = x0; x < x1; x += cStep) {
                    if (mRow[x] < 0.04f) continue;
                    const float maxW = std::max({wRow[x][0], wRow[x][1], wRow[x][2]});
                    const float maxN = std::max({nRow[x][0], nRow[x][1], nRow[x][2]});
                    if (maxW > 0.85f || maxN > 0.85f) continue;
                    for (int c = 0; c < 3; ++c) {
                        dCh[c].push_back(wRow[x][c] - nRow[x][c]);
                    }
                }
            }
            if (dCh[0].size() >= 12) {
                deltaGrid.at<cv::Vec3f>(gy, gx) = cv::Vec3f(
                    std::clamp(percentileInPlace(dCh[0], 0.50f), -0.06f, 0.06f),
                    std::clamp(percentileInPlace(dCh[1], 0.50f), -0.06f, 0.06f),
                    std::clamp(percentileInPlace(dCh[2], 0.50f), -0.06f, 0.06f)
                );
                validGrid.at<uint8_t>(gy, gx) = 1;
            }
        }
    }

    // Fill any empty corner grid cells from nearest valid cell before Gaussian smoothing
    for (int gy = 0; gy < kGridY; ++gy) {
        for (int gx = 0; gx < kGridX; ++gx) {
            if (validGrid.at<uint8_t>(gy, gx) != 0) continue;
            float bestDist = 1e9f;
            cv::Vec3f nearest(0, 0, 0);
            for (int yy = 0; yy < kGridY; ++yy) {
                for (int xx = 0; xx < kGridX; ++xx) {
                    if (validGrid.at<uint8_t>(yy, xx) == 0) continue;
                    const float d = static_cast<float>((yy - gy) * (yy - gy) + (xx - gx) * (xx - gx));
                    if (d < bestDist) {
                        bestDist = d;
                        nearest = deltaGrid.at<cv::Vec3f>(yy, xx);
                    }
                }
            }
            deltaGrid.at<cv::Vec3f>(gy, gx) = nearest;
        }
    }

    cv::GaussianBlur(deltaGrid, deltaGrid, cv::Size(5, 5), 1.15);
    cv::Mat smoothDelta;
    cv::resize(deltaGrid, smoothDelta, cv::Size(cols, rows), 0, 0, cv::INTER_CUBIC);

    for (int y = 0; y < rows; ++y) {
        cv::Vec3f* nRow = warpedNarrowRoi32f.ptr<cv::Vec3f>(y);
        const cv::Vec3f* dRow = smoothDelta.ptr<cv::Vec3f>(y);
        const float* mRow = warpedWeightRoi32f.ptr<float>(y);
        for (int x = 0; x < cols; ++x) {
            if (mRow[x] <= 1e-5f) continue;
            // Apply full low-frequency match along the feather rim and 55% gently across center
            const float rimBlend = 1.0f - 0.45f * mRow[x];
            nRow[x][0] = std::clamp(nRow[x][0] + dRow[x][0] * rimBlend, 0.0f, 1.0f);
            nRow[x][1] = std::clamp(nRow[x][1] + dRow[x][1] * rimBlend, 0.0f, 1.0f);
            nRow[x][2] = std::clamp(nRow[x][2] + dRow[x][2] * rimBlend, 0.0f, 1.0f);
        }
    }
}

} // namespace

MultiCamFusionResult fuseMultiCameraLinearTiffs(
    const std::vector<MultiCamLayerSpec>& layers,
    const std::string& outputTiffPath,
    const std::string& outputPreviewJpgPath,
    int stretchMode,
    const FusionProgressFn& progressCb
) {
    MultiCamFusionResult res;
    if (layers.size() < 2) {
        res.errorMessage = "Fusão multi-câmera requer pelo menos 2 camadas ópticas.";
        return res;
    }

    if (progressCb) {
        progressCb("FUSION_LOAD", 0.08f, "Carregando mestre linear de grande campo...");
    }

    cv::Mat wideBase = loadLinearTiffAsFloat32(layers[0].tiffPath);
    if (wideBase.empty()) {
        res.errorMessage = "Falha ao abrir TIFF linear da lente de campo amplo.";
        return res;
    }

    const int baseOrient = layers[0].sensorOrientation;
    const float wideSw = std::max(0.5f, layers[0].sensorWidthMm);
    const float wideFocal = std::max(0.5f, layers[0].focalLengthMm);
    const float wideFpxNative = static_cast<float>(wideBase.cols) * (wideFocal / wideSw);

    // Determine maximum angular magnification among narrower layers to size super-resolved canvas
    float maxAngularRatio = 1.0f;
    for (size_t i = 1; i < layers.size(); ++i) {
        cv::Mat probeHdr = cv::imread(layers[i].tiffPath, cv::IMREAD_UNCHANGED);
        if (!probeHdr.empty()) {
            const float sw = std::max(0.5f, layers[i].sensorWidthMm);
            const float fl = std::max(0.5f, layers[i].focalLengthMm);
            const float fpx = static_cast<float>(probeHdr.cols) * (fl / sw);
            maxAngularRatio = std::max(maxAngularRatio, fpx / std::max(1.0f, wideFpxNative));
        }
    }

    // Upscale wide canvas up to 1.42x (capped at 5632px wide / ~24MP) so central lens retains HD detail
    float canvasScale = std::clamp(maxAngularRatio, 1.0f, 1.42f);
    if (static_cast<float>(wideBase.cols) * canvasScale > 5632.0f) {
        canvasScale = 5632.0f / static_cast<float>(wideBase.cols);
    }
    const int canvasW = std::max(2, (static_cast<int>(std::round(wideBase.cols * canvasScale)) + 1) & ~1);
    const int canvasH = std::max(2, (static_cast<int>(std::round(wideBase.rows * canvasScale)) + 1) & ~1);

    cv::Mat canvas32f;
    if (canvasW == wideBase.cols && canvasH == wideBase.rows) {
        canvas32f = wideBase;
    } else {
        cv::resize(wideBase, canvas32f, cv::Size(canvasW, canvasH), 0, 0, cv::INTER_CUBIC);
        wideBase.release();
        cv::min(canvas32f, 1.0f, canvas32f);
        cv::max(canvas32f, 0.0f, canvas32f);
    }

    const double canvasFpx = static_cast<double>(wideFpxNative) *
        (static_cast<double>(canvasW) / static_cast<double>(std::max(1, canvas32f.cols == canvasW ? static_cast<int>(std::round(canvasW / canvasScale)) : canvasW)));
    const double trueCanvasFpx = static_cast<double>(canvasW) * (static_cast<double>(wideFocal) / static_cast<double>(wideSw));
    (void)canvasFpx;

    int fusedCount = 1;
    int totalInliers = 0;

    for (size_t i = 1; i < layers.size(); ++i) {
        if (isStackCancelled()) {
            res.errorMessage = "Fusão multi-câmera cancelada.";
            return res;
        }

        const float pctBase = 0.20f + 0.55f * (static_cast<float>(i - 1) / static_cast<float>(layers.size() - 1));
        if (progressCb) {
            char msg[128];
            std::snprintf(msg, sizeof(msg), "Alinhando e fundindo camada HD %zu/%zu (%.1fmm)...",
                          i + 1, layers.size(), layers[i].focalLengthMm);
            progressCb("FUSION_ALIGN", pctBase, msg);
        }

        cv::Mat narrow32f = loadLinearTiffAsFloat32(layers[i].tiffPath);
        if (narrow32f.empty()) {
            LOGW("Skipping empty narrow layer %zu (%s)", i, layers[i].tiffPath.c_str());
            continue;
        }

        // Normalize sensor rotation if orientations differ by 180 degrees
        const int orientDiff = ((layers[i].sensorOrientation - baseOrient) % 360 + 360) % 360;
        if (orientDiff == 180) {
            cv::rotate(narrow32f, narrow32f, cv::ROTATE_180);
        }

        const double narrowSw = std::max(0.5, static_cast<double>(layers[i].sensorWidthMm));
        const double narrowFocal = std::max(0.5, static_cast<double>(layers[i].focalLengthMm));
        const double narrowFpx = static_cast<double>(narrow32f.cols) * (narrowFocal / narrowSw);

        // Rectilinear gnomonic prior scale mapping narrow pixels -> canvas pixels
        const double sPrior = std::clamp(trueCanvasFpx / std::max(1.0, narrowFpx), 0.12, 1.05);
        const double priorFootW = narrow32f.cols * sPrior;
        const double priorFootH = narrow32f.rows * sPrior;

        // Build prior matrix H_prior: narrow (x_n, y_n) -> canvas (x_c, y_c)
        cv::Mat H_prior = (cv::Mat_<double>(3, 3) <<
            sPrior, 0.0,    canvasW * 0.5 - (narrow32f.cols * 0.5) * sPrior,
            0.0,    sPrior, canvasH * 0.5 - (narrow32f.rows * 0.5) * sPrior,
            0.0,    0.0,    1.0);

        // Crop an expanded central search ROI on the canvas (+20% margin around prior footprint)
        const int searchW = std::min(canvasW, std::max(128, static_cast<int>(std::round(priorFootW * 1.40))));
        const int searchH = std::min(canvasH, std::max(128, static_cast<int>(std::round(priorFootH * 1.40))));
        const int searchX0 = std::clamp((canvasW - searchW) / 2, 0, canvasW - searchW);
        const int searchY0 = std::clamp((canvasH - searchH) / 2, 0, canvasH - searchH);
        const cv::Rect searchRect(searchX0, searchY0, searchW, searchH);

        // Downsample searchRect to ~960px wide proxy, and pre-warp narrow32f with H_prior into that same proxy!
        const double proxyScale = std::min(1.0, 960.0 / static_cast<double>(searchW));
        const int proxyW = std::max(96, static_cast<int>(std::round(searchW * proxyScale)));
        const int proxyH = std::max(96, static_cast<int>(std::round(searchH * proxyScale)));

        cv::Mat wideSearchProxy32f;
        cv::resize(canvas32f(searchRect), wideSearchProxy32f, cv::Size(proxyW, proxyH), 0, 0, cv::INTER_AREA);

        // Matrix T_canvas_to_proxy: canvas (x, y) -> proxy ((x - searchX0) * sx, (y - searchY0) * sy)
        const double psx = static_cast<double>(proxyW) / static_cast<double>(searchW);
        const double psy = static_cast<double>(proxyH) / static_cast<double>(searchH);
        cv::Mat T_canvas_to_proxy = (cv::Mat_<double>(3, 3) <<
            psx, 0.0, -searchX0 * psx,
            0.0, psy, -searchY0 * psy,
            0.0, 0.0, 1.0);
        cv::Mat T_proxy_to_canvas = (cv::Mat_<double>(3, 3) <<
            1.0 / psx, 0.0,       static_cast<double>(searchX0),
            0.0,       1.0 / psy, static_cast<double>(searchY0),
            0.0,       0.0,       1.0);

        cv::Mat H_narrow_to_proxy_prior = T_canvas_to_proxy * H_prior;
        cv::Mat narrowPriorProxy32f;
        cv::warpPerspective(
            narrow32f,
            narrowPriorProxy32f,
            H_narrow_to_proxy_prior,
            cv::Size(proxyW, proxyH),
            cv::INTER_LINEAR,
            cv::BORDER_CONSTANT,
            cv::Scalar(0, 0, 0)
        );

        cv::Mat H_corr = cv::Mat::eye(3, 3, CV_64F);
        bool aligned = false;
        int layerInliers = 0;

        // Tier 1: Star Asterism Triangle RANSAC (for night-sky starfields)
        std::vector<StarCentroid> wideStars = detectStars(wideSearchProxy32f, 80);
        std::vector<StarCentroid> narrowStars = detectStars(narrowPriorProxy32f, 80);
        if (wideStars.size() >= 6 && narrowStars.size() >= 6) {
            cv::Mat H_star;
            int starInliers = 0;
            if (computeHomographyTriangleRansac(narrowStars, wideStars, proxyW, proxyH, H_star, starInliers)) {
                if (starInliers >= 5 && isReasonableProxyCorrection(H_star, proxyW, proxyH)) {
                    H_star.convertTo(H_corr, CV_64F);
                    aligned = true;
                    layerInliers = starInliers;
                    LOGI("Layer %zu aligned via Star Triangle RANSAC (%d star inliers)", i, starInliers);
                }
            }
        }

        // Tier 2: AKAZE Keypoint Matching + RANSAC Affine/Homography (for terrestrial, lunar, twilight, indoor scenes)
        if (!aligned) {
            cv::Mat wideGray8 = buildLogFeatureGray8(wideSearchProxy32f);
            cv::Mat narrowGray8 = buildLogFeatureGray8(narrowPriorProxy32f);

            // Mask valid interior of narrowPriorProxy so border step edges do not generate false keypoints
            cv::Mat priorOnes(narrow32f.rows, narrow32f.cols, CV_8UC1, cv::Scalar(255));
            cv::Mat narrowProxyMask;
            cv::warpPerspective(priorOnes, narrowProxyMask, H_narrow_to_proxy_prior, cv::Size(proxyW, proxyH),
                                cv::INTER_NEAREST, cv::BORDER_CONSTANT, cv::Scalar(0));
            cv::erode(narrowProxyMask, narrowProxyMask, cv::getStructuringElement(cv::MORPH_RECT, cv::Size(11, 11)));

            cv::Ptr<cv::AKAZE> akaze = cv::AKAZE::create();
            akaze->setThreshold(0.00045);
            std::vector<cv::KeyPoint> kpN, kpW;
            cv::Mat descN, descW;
            akaze->detectAndCompute(narrowGray8, narrowProxyMask, kpN, descN);
            akaze->detectAndCompute(wideGray8, cv::noArray(), kpW, descW);

            if (!descN.empty() && !descW.empty() && kpN.size() >= 10 && kpW.size() >= 10) {
                cv::BFMatcher matcher(cv::NORM_HAMMING);
                std::vector<std::vector<cv::DMatch>> knn;
                matcher.knnMatch(descN, descW, knn, 2);

                std::vector<cv::Point2f> ptsN, ptsW;
                for (const auto& m : knn) {
                    if (m.size() == 2 && m[0].distance < 0.78f * m[1].distance) {
                        const cv::Point2f pn = kpN[m[0].queryIdx].pt;
                        const cv::Point2f pw = kpW[m[0].trainIdx].pt;
                        // Co-mounted lens parallax/offset is bounded within 24% of proxy
                        if (std::hypot(pw.x - pn.x, pw.y - pn.y) < std::max(proxyW, proxyH) * 0.24f) {
                            ptsN.push_back(pn);
                            ptsW.push_back(pw);
                        }
                    }
                }

                if (ptsN.size() >= 8) {
                    cv::Mat inlierMask;
                    // First try 4-DOF similarity (scale + rotation + translation) — super stable against local parallax
                    cv::Mat aff2x3 = cv::estimateAffinePartial2D(
                        ptsN, ptsW, inlierMask, cv::RANSAC, 4.0, 2000, 0.99, 10
                    );
                    int inl = inlierMask.empty() ? 0 : cv::countNonZero(inlierMask);
                    if (!aff2x3.empty() && inl >= 8) {
                        cv::Mat H_cand = cv::Mat::eye(3, 3, CV_64F);
                        aff2x3.convertTo(H_cand.rowRange(0, 2), CV_64F);
                        if (isReasonableProxyCorrection(H_cand, proxyW, proxyH)) {
                            H_corr = H_cand;
                            aligned = true;
                            layerInliers = inl;
                            LOGI("Layer %zu aligned via AKAZE Similarity RANSAC (%d/%zu inliers)",
                                 i, inl, ptsN.size());
                        }
                    }
                }
            }
        }

        // Tier 3: Sub-pixel ECC refinement on smooth log-luminance
        {
            cv::Mat wGray = buildLogFeatureGray8(wideSearchProxy32f);
            cv::Mat nGray = buildLogFeatureGray8(narrowPriorProxy32f);
            cv::Mat wF, nF;
            wGray.convertTo(wF, CV_32F, 1.0 / 255.0);
            nGray.convertTo(nF, CV_32F, 1.0 / 255.0);
            cv::GaussianBlur(wF, wF, cv::Size(5, 5), 1.1);
            cv::GaussianBlur(nF, nF, cv::Size(5, 5), 1.1);

            cv::Mat priorOnes(narrow32f.rows, narrow32f.cols, CV_8UC1, cv::Scalar(255));
            cv::Mat eccMask;
            cv::warpPerspective(priorOnes, eccMask, H_narrow_to_proxy_prior, cv::Size(proxyW, proxyH),
                                cv::INTER_NEAREST, cv::BORDER_CONSTANT, cv::Scalar(0));
            cv::erode(eccMask, eccMask, cv::getStructuringElement(cv::MORPH_RECT, cv::Size(15, 15)));

            // ECC warpMatrix maps template (nF) -> input (wF) when WARP_INVERSE_MAP is NOT used:
            // Actually OpenCV findTransformECC minimizes || wF(warp(x)) - nF(x) ||, so warp_matrix maps nF -> wF!
            cv::Mat warp2x3(2, 3, CV_32F);
            H_corr.rowRange(0, 2).convertTo(warp2x3, CV_32F);
            try {
                const double cc = cv::findTransformECC(
                    nF, wF, warp2x3, cv::MOTION_AFFINE,
                    cv::TermCriteria(cv::TermCriteria::COUNT + cv::TermCriteria::EPS, 45, 1e-4),
                    eccMask, 5
                );
                // Note: findTransformECC(template=nF, input=wF) finds W such that wF(W*x) ~ nF(x),
                // meaning W maps template (narrow) coords -> input (wide) coords!
                if (cc >= 0.48) {
                    cv::Mat H_ecc = cv::Mat::eye(3, 3, CV_64F);
                    warp2x3.convertTo(H_ecc.rowRange(0, 2), CV_64F);
                    if (isReasonableProxyCorrection(H_ecc, proxyW, proxyH)) {
                        H_corr = H_ecc;
                        if (!aligned) {
                            aligned = true;
                            layerInliers = 12;
                        }
                        LOGI("Layer %zu polished via ECC sub-pixel affine (ZNCC=%.3f)", i, cc);
                    }
                }
            } catch (const cv::Exception&) {
                // Keep Star/AKAZE/Optical-Prior transform seamlessly
            }
        }

        totalInliers += layerInliers;
        cv::Mat H_narrow_to_canvas = T_proxy_to_canvas * H_corr * H_narrow_to_proxy_prior;
        H_narrow_to_canvas /= H_narrow_to_canvas.at<double>(2, 2);

        // Compute tight destination bounding box of warped narrow corners on the canvas
        std::vector<cv::Point2f> srcCorners = {
            {0.0f, 0.0f},
            {static_cast<float>(narrow32f.cols), 0.0f},
            {static_cast<float>(narrow32f.cols), static_cast<float>(narrow32f.rows)},
            {0.0f, static_cast<float>(narrow32f.rows)}
        };
        std::vector<cv::Point2f> dstCorners;
        cv::perspectiveTransform(srcCorners, dstCorners, H_narrow_to_canvas);

        float minX = static_cast<float>(canvasW), minY = static_cast<float>(canvasH);
        float maxX = 0.0f, maxY = 0.0f;
        for (const auto& pt : dstCorners) {
            minX = std::min(minX, pt.x);
            minY = std::min(minY, pt.y);
            maxX = std::max(maxX, pt.x);
            maxY = std::max(maxY, pt.y);
        }
        const int rx0 = std::clamp(static_cast<int>(std::floor(minX)) - 2, 0, canvasW - 1);
        const int ry0 = std::clamp(static_cast<int>(std::floor(minY)) - 2, 0, canvasH - 1);
        const int rx1 = std::clamp(static_cast<int>(std::ceil(maxX)) + 2, rx0 + 1, canvasW);
        const int ry1 = std::clamp(static_cast<int>(std::ceil(maxY)) + 2, ry0 + 1, canvasH);
        const cv::Rect blendRoi(rx0, ry0, rx1 - rx0, ry1 - ry0);
        if (blendRoi.width < 32 || blendRoi.height < 32) continue;

        cv::Mat T_shift = (cv::Mat_<double>(3, 3) <<
            1.0, 0.0, -static_cast<double>(rx0),
            0.0, 1.0, -static_cast<double>(ry0),
            0.0, 0.0, 1.0);
        cv::Mat H_roi = T_shift * H_narrow_to_canvas;

        // Warp high-resolution linear narrow image & its 2D raised-cosine feather mask into blendRoi
        cv::Mat warpedNarrowRoi;
        cv::warpPerspective(
            narrow32f,
            warpedNarrowRoi,
            H_roi,
            blendRoi.size(),
            cv::INTER_CUBIC,
            cv::BORDER_CONSTANT,
            cv::Scalar(0, 0, 0)
        );
        cv::min(warpedNarrowRoi, 1.0f, warpedNarrowRoi);
        cv::max(warpedNarrowRoi, 0.0f, warpedNarrowRoi);

        cv::Mat nativeFeather = buildRaisedCosineMask32f(narrow32f.cols, narrow32f.rows, 0.12f);
        narrow32f.release();

        cv::Mat warpedWeightRoi;
        cv::warpPerspective(
            nativeFeather,
            warpedWeightRoi,
            H_roi,
            blendRoi.size(),
            cv::INTER_LINEAR,
            cv::BORDER_CONSTANT,
            cv::Scalar(0)
        );
        nativeFeather.release();

        cv::Mat canvasRoi = canvas32f(blendRoi);
        calibrateNarrowPhotometryToWide(warpedNarrowRoi, canvasRoi, warpedWeightRoi);

        // Seamless linear blend with HDR highlight saturation protection
        for (int y = 0; y < blendRoi.height; ++y) {
            cv::Vec3f* dstRow = canvasRoi.ptr<cv::Vec3f>(y);
            const cv::Vec3f* narRow = warpedNarrowRoi.ptr<cv::Vec3f>(y);
            const float* wgtRow = warpedWeightRoi.ptr<float>(y);
            for (int x = 0; x < blendRoi.width; ++x) {
                float alpha = std::clamp(wgtRow[x], 0.0f, 1.0f);
                if (alpha <= 1e-5f) continue;

                const cv::Vec3f wPx = dstRow[x];
                const cv::Vec3f nPx = narRow[x];
                const float maxN = std::max({nPx[0], nPx[1], nPx[2]});
                const float maxW = std::max({wPx[0], wPx[1], wPx[2]});
                if (maxN > 0.93f && maxW < 0.88f) {
                    const float hdrKeepWide = std::clamp((maxN - 0.93f) / 0.065f, 0.0f, 0.80f);
                    alpha *= (1.0f - hdrKeepWide);
                }

                const float invA = 1.0f - alpha;
                dstRow[x][0] = std::clamp(wPx[0] * invA + nPx[0] * alpha, 0.0f, 1.0f);
                dstRow[x][1] = std::clamp(wPx[1] * invA + nPx[1] * alpha, 0.0f, 1.0f);
                dstRow[x][2] = std::clamp(wPx[2] * invA + nPx[2] * alpha, 0.0f, 1.0f);
            }
        }

        fusedCount++;
    }

    if (progressCb) {
        progressCb("FUSION_EXPORT", 0.84f, "Exportando mestre linear 16-bit multi-câmera e revelação...");
    }

    std::vector<StarCentroid> finalStars = detectStars(canvas32f, 160);
    res.starCount = static_cast<int>(finalStars.size());
    res.medianFwhmPx = computeMedianFwhm(finalStars);

    if (!exportLinearTiff16(canvas32f, outputTiffPath)) {
        res.errorMessage = "Falha ao gravar TIFF linear 16-bit da fusão multi-câmera.";
        return res;
    }

    cv::Mat fullValid(canvasH, canvasW, CV_8UC1, cv::Scalar(255));
    if (!exportAutoStretchPreviewJpeg(canvas32f, fullValid, outputPreviewJpgPath, stretchMode, 94)) {
        res.errorMessage = "Falha ao renderizar preview JPEG da fusão multi-câmera.";
        return res;
    }

    res.success = true;
    res.outWidth = canvasW;
    res.outHeight = canvasH;
    res.fusedLayers = fusedCount;
    res.totalInliers = totalInliers;
    LOGI("Multi-camera linear FOV fusion complete: %dx%d (%d layers fused, %d align inliers, %d stars)",
         canvasW, canvasH, fusedCount, totalInliers, res.starCount);
    return res;
}

} // namespace astro
