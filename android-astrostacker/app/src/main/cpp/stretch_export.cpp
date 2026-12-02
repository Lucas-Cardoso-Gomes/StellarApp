#include "stretch_export.hpp"

#include <algorithm>
#include <cmath>
#include <vector>
#include <opencv2/imgcodecs.hpp>

namespace astro {

namespace {

float channelQuantile(const cv::Mat& bgr32f, int channel, float q, int stride = 4) {
    std::vector<float> vals;
    vals.reserve((bgr32f.rows / stride + 1) * (bgr32f.cols / stride + 1));
    for (int y = 0; y < bgr32f.rows; y += stride) {
        const cv::Vec3f* row = bgr32f.ptr<cv::Vec3f>(y);
        for (int x = 0; x < bgr32f.cols; x += stride) {
            const float v = row[x][channel];
            if (v > 0.0f) vals.push_back(v);
        }
    }
    if (vals.empty()) return 0.0f;
    const size_t idx = static_cast<size_t>(std::clamp(q, 0.0f, 1.0f) * (vals.size() - 1));
    std::nth_element(vals.begin(), vals.begin() + idx, vals.end());
    return vals[idx];
}

} // namespace

bool exportLinearTiff16(const cv::Mat& linearBgr32f, const std::string& tiffPath) {
    if (linearBgr32f.empty()) return false;

    cv::Mat clamped;
    cv::min(linearBgr32f, 1.0, clamped);
    cv::max(clamped, 0.0, clamped);

    cv::Mat out16;
    clamped.convertTo(out16, CV_16UC3, 65535.0);
    return cv::imwrite(tiffPath, out16);
}

bool exportAutoStretchPreviewJpeg(const cv::Mat& linearBgr32f, const std::string& jpegPath, int quality) {
    if (linearBgr32f.empty()) return false;

    // 1. Estimate dark sky floor (15th percentile) and highlight anchor (99.6th percentile) per channel
    float black[3];
    float high[3];
    for (int c = 0; c < 3; ++c) {
        black[c] = channelQuantile(linearBgr32f, c, 0.15f);
        high[c] = channelQuantile(linearBgr32f, c, 0.996f);
    }

    // 2. Gray-world white balance on dynamic range above sky background
    float span[3];
    for (int c = 0; c < 3; ++c) {
        span[c] = std::max(1e-4f, high[c] - black[c]);
    }
    const float targetSpan = (span[0] + span[1] + span[2]) / 3.0f;
    float wbGain[3] = {
        std::clamp(targetSpan / span[0], 0.5f, 2.5f),
        std::clamp(targetSpan / span[1], 0.5f, 2.5f),
        std::clamp(targetSpan / span[2], 0.5f, 2.5f)
    };

    // 3. Non-linear Asinh stretch + sRGB gamma
    constexpr float beta = 20.0f;
    const float invAsinhBeta = 1.0f / std::asinh(beta);
    const float stretchScale = std::max(1e-4f, targetSpan);

    cv::Mat preview8(linearBgr32f.rows, linearBgr32f.cols, CV_8UC3);
    for (int y = 0; y < linearBgr32f.rows; ++y) {
        const cv::Vec3f* srcRow = linearBgr32f.ptr<cv::Vec3f>(y);
        cv::Vec3b* dstRow = preview8.ptr<cv::Vec3b>(y);

        for (int x = 0; x < linearBgr32f.cols; ++x) {
            for (int c = 0; c < 3; ++c) {
                const float norm = std::max(0.0f, (srcRow[x][c] - black[c]) * wbGain[c]) / stretchScale;
                const float asinhVal = std::clamp(std::asinh(beta * norm) * invAsinhBeta, 0.0f, 1.0f);
                const float srgb = (asinhVal <= 0.0031308f)
                    ? (12.92f * asinhVal)
                    : (1.055f * std::pow(asinhVal, 1.0f / 2.4f) - 0.055f);
                dstRow[x][c] = static_cast<uint8_t>(std::clamp(srgb * 255.0f + 0.5f, 0.0f, 255.0f));
            }
        }
    }

    return cv::imwrite(jpegPath, preview8, {cv::IMWRITE_JPEG_QUALITY, quality});
}

} // namespace astro
