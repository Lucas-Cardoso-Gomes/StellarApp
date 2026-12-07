#include "stretch_export.hpp"

#include <algorithm>
#include <cmath>
#include <vector>
#include <android/log.h>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#define LOG_TAG "AstroStretch"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace astro {

namespace {

inline float linearToSrgb(float x) {
    const float c = std::clamp(x, 0.0f, 1.0f);
    return (c <= 0.0031308f)
        ? (12.92f * c)
        : (1.055f * std::pow(c, 1.0f / 2.4f) - 0.055f);
}

inline float sampleQuantile(std::vector<float>& vals, float q) {
    if (vals.empty()) return 0.0f;
    const size_t idx = static_cast<size_t>(std::clamp(q, 0.0f, 1.0f) * (vals.size() - 1));
    std::nth_element(vals.begin(), vals.begin() + idx, vals.end());
    return vals[idx];
}

void computeMedianAndSigma(
    const cv::Mat& img,
    const cv::Mat& validMask,
    int channel, // -1 for single-channel CV_32FC1, 0..2 for CV_32FC3
    float& outMedian,
    float& outSigma,
    int stride = 4
) {
    const bool hasMask = !validMask.empty() && validMask.rows == img.rows && validMask.cols == img.cols;
    std::vector<float> vals;
    vals.reserve((img.rows / stride + 1) * (img.cols / stride + 1));

    for (int y = 0; y < img.rows; y += stride) {
        const uint8_t* mRow = hasMask ? validMask.ptr<uint8_t>(y) : nullptr;
        if (channel < 0) {
            const float* row = img.ptr<float>(y);
            for (int x = 0; x < img.cols; x += stride) {
                if (!mRow || mRow[x] != 0) vals.push_back(row[x]);
            }
        } else {
            const cv::Vec3f* row = img.ptr<cv::Vec3f>(y);
            for (int x = 0; x < img.cols; x += stride) {
                if (!mRow || mRow[x] != 0) vals.push_back(row[x][channel]);
            }
        }
    }

    if (vals.empty()) {
        outMedian = 0.0f;
        outSigma = 1e-5f;
        return;
    }

    outMedian = sampleQuantile(vals, 0.5f);
    for (float& v : vals) {
        v = std::abs(v - outMedian);
    }
    const float mad = sampleQuantile(vals, 0.5f);
    outSigma = std::max(1.4826f * mad, 1e-6f);
}

void renderNaturalFilmic(
    const cv::Mat& linearBgr32f,
    const cv::Mat& validMask,
    float medL,
    float p99,
    cv::Mat& outBgr8
) {
    // Gentle exposure lift only for moderately underexposed natural scenes (never boost pure dark sky)
    float gain = 1.0f;
    if (medL > 0.035f && p99 > 0.05f && p99 < 0.72f) {
        gain = std::min(2.0f, 0.72f / p99);
    }

    const bool hasMask = !validMask.empty() && validMask.rows == linearBgr32f.rows && validMask.cols == linearBgr32f.cols;
    outBgr8.create(linearBgr32f.rows, linearBgr32f.cols, CV_8UC3);

    for (int y = 0; y < linearBgr32f.rows; ++y) {
        const cv::Vec3f* srcRow = linearBgr32f.ptr<cv::Vec3f>(y);
        const uint8_t* mRow = hasMask ? validMask.ptr<uint8_t>(y) : nullptr;
        cv::Vec3b* dstRow = outBgr8.ptr<cv::Vec3b>(y);

        for (int x = 0; x < linearBgr32f.cols; ++x) {
            if (mRow && mRow[x] == 0) {
                dstRow[x] = cv::Vec3b(0, 0, 0);
                continue;
            }

            const float b = std::max(0.0f, srcRow[x][0] * gain);
            const float g = std::max(0.0f, srcRow[x][1] * gain);
            const float r = std::max(0.0f, srcRow[x][2] * gain);

            const float I = 0.0722f * b + 0.7152f * g + 0.2126f * r;
            if (I <= 1e-7f) {
                dstRow[x] = cv::Vec3b(0, 0, 0);
                continue;
            }

            // C1-continuous highlight shoulder: exact linear up to 0.60, smooth roll-off to 1.0
            const float Itm = (I <= 0.60f)
                ? I
                : (0.60f + 0.40f * std::tanh((I - 0.60f) / 0.40f));
            const float ratio = Itm / I;

            float rb = b * ratio;
            float rg = g * ratio;
            float rr = r * ratio;

            // Soft highlight desaturation toward white if any channel exceeds 1.0
            const float maxC = std::max(rr, std::max(rg, rb));
            if (maxC > 1.0f) {
                const float invMax = 1.0f / maxC;
                rb *= invMax;
                rg *= invMax;
                rr *= invMax;
            }

            dstRow[x][0] = static_cast<uint8_t>(std::clamp(linearToSrgb(rb) * 255.0f + 0.5f, 0.0f, 255.0f));
            dstRow[x][1] = static_cast<uint8_t>(std::clamp(linearToSrgb(rg) * 255.0f + 0.5f, 0.0f, 255.0f));
            dstRow[x][2] = static_cast<uint8_t>(std::clamp(linearToSrgb(rr) * 255.0f + 0.5f, 0.0f, 255.0f));
        }
    }
}

void renderAstroLuptonAsinh(
    const cv::Mat& linearBgr32f,
    const cv::Mat& validMask,
    bool deepMode,
    cv::Mat& outBgr8
) {
    const int h = linearBgr32f.rows;
    const int w = linearBgr32f.cols;
    const bool hasMask = !validMask.empty() && validMask.rows == h && validMask.cols == w;

    // 1. Estimate smooth low-frequency sky-glow / light-pollution gradient at coarse resolution
    //    so nebulae and Milky Way structures are preserved while broad gradients are neutralized.
    const int longSide = std::max(h, w);
    const double sScale = std::min(0.125, 64.0 / static_cast<double>(std::max(1, longSide)));
    const int sw = std::max(12, static_cast<int>(std::round(w * sScale)));
    const int sh = std::max(12, static_cast<int>(std::round(h * sScale)));

    cv::Mat small;
    cv::resize(linearBgr32f, small, cv::Size(sw, sh), 0, 0, cv::INTER_AREA);
    const int ksize = std::max(5, ((std::min(sw, sh) / 4) | 1));
    cv::Mat kern = cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(ksize, ksize));
    const double blurSigma = std::max(3.0, static_cast<double>(std::min(sw, sh)) * 0.18);

    std::vector<cv::Mat> chSmall(3);
    cv::split(small, chSmall);
    for (int c = 0; c < 3; ++c) {
        cv::Mat opened;
        cv::morphologyEx(chSmall[c], opened, cv::MORPH_OPEN, kern);
        cv::GaussianBlur(opened, chSmall[c], cv::Size(0, 0), blurSigma);
    }
    cv::Mat bgSmall;
    cv::merge(chSmall, bgSmall);
    cv::Mat bgFull;
    cv::resize(bgSmall, bgFull, cv::Size(w, h), 0, 0, cv::INTER_LINEAR);

    cv::Mat residual = linearBgr32f - bgFull;
    bgFull.release();

    // 2. Robust per-channel sky median & MAD noise on gradient-subtracted residual
    float rMed[3];
    float rSig[3];
    for (int c = 0; c < 3; ++c) {
        computeMedianAndSigma(residual, validMask, c, rMed[c], rSig[c], 4);
    }

    const float sigmaLum = std::max(
        0.0722f * rSig[0] + 0.7152f * rSig[1] + 0.2126f * rSig[2],
        1e-6f
    );

    // Anchor black point at median - 1.5*sigma per channel (additive neutralization keeps star colors true)
    const float bp[3] = {
        rMed[0] - 1.5f * rSig[0],
        rMed[1] - 1.5f * rSig[1],
        rMed[2] - 1.5f * rSig[2]
    };

    // 3. Sample shifted luminance to find high-percentile highlight anchor (99.9%)
    std::vector<float> lumSamples;
    lumSamples.reserve((h / 4 + 1) * (w / 4 + 1));
    for (int y = 0; y < h; y += 4) {
        const cv::Vec3f* row = residual.ptr<cv::Vec3f>(y);
        const uint8_t* mRow = hasMask ? validMask.ptr<uint8_t>(y) : nullptr;
        for (int x = 0; x < w; x += 4) {
            if (mRow && mRow[x] == 0) continue;
            const float sb = std::max(0.0f, row[x][0] - bp[0]);
            const float sg = std::max(0.0f, row[x][1] - bp[1]);
            const float sr = std::max(0.0f, row[x][2] - bp[2]);
            lumSamples.push_back(0.0722f * sb + 0.7152f * sg + 0.2126f * sr);
        }
    }

    const float iHi = sampleQuantile(lumSamples, 0.999f);

    // 4. Noise-floor-capped Lupton (2004) Color-Preserving Asinh stretch (maps directly to display [0,1];
    //    NO double sRGB gamma on top of asinh!).
    //    Near background, d(out)/d(I) = (beta / asinh(beta)) / scale.
    //    Capping slope * sigmaLum <= maxDispNoise guarantees dark / low-ISO shots NEVER explode into static!
    const float beta = deepMode ? 32.0f : 16.0f;
    const float invAsinhBeta = 1.0f / std::asinh(beta);
    const float initSlopeFactor = beta * invAsinhBeta;
    const float maxDispNoise = deepMode ? 0.032f : 0.020f;
    const float minScaleFloor = deepMode ? 0.04f : 0.08f;

    const float noiseLimitedScale = (initSlopeFactor * sigmaLum) / maxDispNoise;
    const float scale = std::max(std::max(iHi, minScaleFloor), noiseLimitedScale);
    const float invScale = 1.0f / scale;

    LOGI("Astro stretch (%s): sigmaLum=%.6f iHi=%.5f scale=%.5f (noiseCap=%.5f)",
         deepMode ? "DEEP" : "SOFT", sigmaLum, iHi, scale, noiseLimitedScale);

    outBgr8.create(h, w, CV_8UC3);
    for (int y = 0; y < h; ++y) {
        const cv::Vec3f* srcRow = residual.ptr<cv::Vec3f>(y);
        const uint8_t* mRow = hasMask ? validMask.ptr<uint8_t>(y) : nullptr;
        cv::Vec3b* dstRow = outBgr8.ptr<cv::Vec3b>(y);

        for (int x = 0; x < w; ++x) {
            if (mRow && mRow[x] == 0) {
                dstRow[x] = cv::Vec3b(0, 0, 0);
                continue;
            }

            const float sb = std::max(0.0f, srcRow[x][0] - bp[0]);
            const float sg = std::max(0.0f, srcRow[x][1] - bp[1]);
            const float sr = std::max(0.0f, srcRow[x][2] - bp[2]);

            const float I = 0.0722f * sb + 0.7152f * sg + 0.2126f * sr;
            if (I <= 1e-7f) {
                dstRow[x] = cv::Vec3b(0, 0, 0);
                continue;
            }

            const float iOut = std::asinh(beta * (I * invScale)) * invAsinhBeta;
            const float ratio = iOut / I;

            float ob = sb * ratio;
            float og = sg * ratio;
            float or_ = sr * ratio;

            // Preserve hue while rolling saturated star cores cleanly to white
            const float maxC = std::max(or_, std::max(og, ob));
            if (maxC > 1.0f) {
                const float invMax = 1.0f / maxC;
                ob *= invMax;
                og *= invMax;
                or_ *= invMax;
            }

            dstRow[x][0] = static_cast<uint8_t>(std::clamp(ob * 255.0f + 0.5f, 0.0f, 255.0f));
            dstRow[x][1] = static_cast<uint8_t>(std::clamp(og * 255.0f + 0.5f, 0.0f, 255.0f));
            dstRow[x][2] = static_cast<uint8_t>(std::clamp(or_ * 255.0f + 0.5f, 0.0f, 255.0f));
        }
    }
    residual.release();

    // 5. Luminance-masked shadow chroma smoothing: keeps luminance Y and stars 100% razor-sharp
    //    while eliminating smartphone RGB color blotches in the dark sky background.
    cv::Mat ycrcb;
    cv::cvtColor(outBgr8, ycrcb, cv::COLOR_BGR2YCrCb);
    std::vector<cv::Mat> planes(3);
    cv::split(ycrcb, planes);

    cv::Mat crSmooth, cbSmooth;
    cv::GaussianBlur(planes[1], crSmooth, cv::Size(7, 7), 2.0);
    cv::GaussianBlur(planes[2], cbSmooth, cv::Size(7, 7), 2.0);

    for (int y = 0; y < h; ++y) {
        const uint8_t* yRow = planes[0].ptr<uint8_t>(y);
        uint8_t* crRow = planes[1].ptr<uint8_t>(y);
        uint8_t* cbRow = planes[2].ptr<uint8_t>(y);
        const uint8_t* crS = crSmooth.ptr<uint8_t>(y);
        const uint8_t* cbS = cbSmooth.ptr<uint8_t>(y);

        for (int x = 0; x < w; ++x) {
            const float yNorm = static_cast<float>(yRow[x]) * (1.0f / 255.0f);
            if (yNorm >= 0.25f) continue;
            const float t = std::clamp((yNorm - 0.08f) / (0.25f - 0.08f), 0.0f, 1.0f);
            const float wShadow = 0.75f * (1.0f - (t * t * (3.0f - 2.0f * t)));
            const float invW = 1.0f - wShadow;
            crRow[x] = static_cast<uint8_t>(std::clamp(crRow[x] * invW + crS[x] * wShadow + 0.5f, 0.0f, 255.0f));
            cbRow[x] = static_cast<uint8_t>(std::clamp(cbRow[x] * invW + cbS[x] * wShadow + 0.5f, 0.0f, 255.0f));
        }
    }

    cv::merge(planes, ycrcb);
    cv::cvtColor(ycrcb, outBgr8, cv::COLOR_YCrCb2BGR);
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

bool exportAutoStretchPreviewJpeg(
    const cv::Mat& linearBgr32f,
    const cv::Mat& validMask,
    const std::string& jpegPath,
    int stretchMode,
    int quality
) {
    if (linearBgr32f.empty()) return false;

    const bool hasMask = !validMask.empty() &&
                         validMask.rows == linearBgr32f.rows &&
                         validMask.cols == linearBgr32f.cols;

    // Sample scene luminance to distinguish dark night sky from Moon / twilight / daylight scenes
    std::vector<float> lumSamples;
    lumSamples.reserve((linearBgr32f.rows / 4 + 1) * (linearBgr32f.cols / 4 + 1));
    for (int y = 0; y < linearBgr32f.rows; y += 4) {
        const cv::Vec3f* row = linearBgr32f.ptr<cv::Vec3f>(y);
        const uint8_t* mRow = hasMask ? validMask.ptr<uint8_t>(y) : nullptr;
        for (int x = 0; x < linearBgr32f.cols; x += 4) {
            if (mRow && mRow[x] == 0) continue;
            lumSamples.push_back(0.0722f * row[x][0] + 0.7152f * row[x][1] + 0.2126f * row[x][2]);
        }
    }

    const float medL = sampleQuantile(lumSamples, 0.5f);
    const float p99 = sampleQuantile(lumSamples, 0.99f);

    const bool useNatural = (stretchMode == static_cast<int>(StretchMode::NATURAL)) ||
                            (stretchMode == static_cast<int>(StretchMode::AUTO) &&
                             (medL > 0.035f || p99 > 0.25f));

    cv::Mat preview8;
    if (useNatural) {
        LOGI("Rendering NATURAL filmic preview (mode=%d, medL=%.4f, p99=%.4f)", stretchMode, medL, p99);
        renderNaturalFilmic(linearBgr32f, validMask, medL, p99, preview8);
    } else {
        const bool deep = (stretchMode == static_cast<int>(StretchMode::ASTRO_DEEP));
        renderAstroLuptonAsinh(linearBgr32f, validMask, deep, preview8);
    }

    return cv::imwrite(jpegPath, preview8, {cv::IMWRITE_JPEG_QUALITY, std::clamp(quality, 60, 100)});
}

bool restretchLinearTiffToJpeg(
    const std::string& tiffPath,
    const std::string& jpegPath,
    int stretchMode,
    int quality
) {
    cv::Mat img16 = cv::imread(tiffPath, cv::IMREAD_UNCHANGED);
    if (img16.empty()) {
        LOGE("Cannot read linear TIFF for restretch: %s", tiffPath.c_str());
        return false;
    }

    cv::Mat bgr32f;
    if (img16.depth() == CV_16U) {
        img16.convertTo(bgr32f, CV_32FC3, 1.0 / 65535.0);
    } else if (img16.depth() == CV_8U) {
        img16.convertTo(bgr32f, CV_32FC3, 1.0 / 255.0);
    } else if (img16.depth() == CV_32F) {
        bgr32f = img16;
    } else {
        LOGE("Unsupported TIFF depth %d in %s", img16.depth(), tiffPath.c_str());
        return false;
    }

    if (bgr32f.channels() == 1) {
        cv::cvtColor(bgr32f, bgr32f, cv::COLOR_GRAY2BGR);
    } else if (bgr32f.channels() == 4) {
        cv::cvtColor(bgr32f, bgr32f, cv::COLOR_BGRA2BGR);
    }

    return exportAutoStretchPreviewJpeg(bgr32f, cv::Mat(), jpegPath, stretchMode, quality);
}

} // namespace astro
