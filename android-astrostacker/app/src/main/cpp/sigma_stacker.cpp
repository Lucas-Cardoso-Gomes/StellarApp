#include "sigma_stacker.hpp"
#include "raw_demosaic.hpp"
#include "star_align.hpp"
#include "stretch_export.hpp"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <filesystem>
#include <numeric>
#include <vector>
#include <android/log.h>
#include <opencv2/core/utility.hpp>
#include <opencv2/imgproc.hpp>

#define LOG_TAG "AstroSigmaStacker"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace astro {

namespace {

struct TempCleaner {
    std::vector<std::string>& files;
    ~TempCleaner() {
        std::error_code ec;
        for (const auto& f : files) {
            if (!f.empty()) std::filesystem::remove(f, ec);
        }
    }
};

struct AlignedFrameEntry {
    int frameIdx = 0;
    cv::Mat H; // 3x3 CV_64F (empty for reference frame -> identity)
};

inline float computeMedianInPlace(std::vector<float>& buf, size_t count) {
    const size_t mid = count / 2;
    std::nth_element(buf.begin(), buf.begin() + mid, buf.begin() + count);
    float med = buf[mid];
    if ((count & 1U) == 0U) {
        const float lower = *std::max_element(buf.begin(), buf.begin() + mid);
        med = 0.5f * (med + lower);
    }
    return med;
}

inline float sigmaClippedMean(
    std::vector<float>& vals,
    std::vector<float>& scratch,
    float kappa,
    int iterations
) {
    const size_t n = vals.size();
    if (n == 0) return 0.0f;
    if (n == 1) return vals[0];
    if (n == 2) return 0.5f * (vals[0] + vals[1]);

    size_t count = n;
    for (int iter = 0; iter < iterations && count >= 3; ++iter) {
        const float median = computeMedianInPlace(vals, count);

        float sigma = 0.0f;
        // First iteration uses MAD sigma when count >= 5 so a single satellite/cosmic-ray
        // outlier cannot inflate stddev and evade rejection.
        if (iter == 0 && count >= 5) {
            scratch.resize(count);
            for (size_t i = 0; i < count; ++i) {
                scratch[i] = std::abs(vals[i] - median);
            }
            const float mad = computeMedianInPlace(scratch, count);
            sigma = 1.4826f * mad;
        }
        if (sigma <= 1e-6f) {
            double sqSum = 0.0;
            for (size_t i = 0; i < count; ++i) {
                const double d = static_cast<double>(vals[i]) - median;
                sqSum += d * d;
            }
            sigma = static_cast<float>(std::sqrt(sqSum / static_cast<double>(count)));
        }
        if (sigma <= 1e-7f) break;

        const float limit = kappa * sigma;
        size_t kept = 0;
        for (size_t i = 0; i < count; ++i) {
            if (std::abs(vals[i] - median) <= limit) {
                vals[kept++] = vals[i];
            }
        }
        if (kept == 0) {
            vals[0] = median;
            count = 1;
            break;
        }
        if (kept == count) break;
        count = kept;
    }

    double sum = 0.0;
    for (size_t i = 0; i < count; ++i) {
        sum += vals[i];
    }
    return static_cast<float>(sum / static_cast<double>(count));
}

inline const float* frameBlackLevel(const StackConfig& cfg, int idx) {
    if (idx >= 0 && static_cast<size_t>(idx) < cfg.frameBlackLevels.size()) {
        return cfg.frameBlackLevels[idx].data();
    }
    return cfg.blackLevel;
}

inline float frameWhiteLevel(const StackConfig& cfg, int idx) {
    if (idx >= 0 && static_cast<size_t>(idx) < cfg.frameWhiteLevels.size()) {
        return cfg.frameWhiteLevels[idx];
    }
    return cfg.whiteLevel;
}

/**
 * Converts a linear CV_32FC3 BGR image + optional valid mask into packed CV_16UC3 where
 * invalid pixels are encoded as exact sentinel (0, 0, 0) and valid pixels are clamped >= 1
 * on channel 0. This eliminates the separate 1-byte mask file per frame.
 */
void encodeWarpedToSentinelU16(
    const cv::Mat& bgr32f,
    const cv::Mat& validMask, // may be empty -> all valid
    cv::Mat& outU16
) {
    const int h = bgr32f.rows;
    const int w = bgr32f.cols;
    const bool hasMask = !validMask.empty() && validMask.rows == h && validMask.cols == w;
    outU16.create(h, w, CV_16UC3);

    cv::parallel_for_(cv::Range(0, h), [&](const cv::Range& range) {
        for (int y = range.start; y < range.end; ++y) {
            const cv::Vec3f* src = bgr32f.ptr<cv::Vec3f>(y);
            const uint8_t* mRow = hasMask ? validMask.ptr<uint8_t>(y) : nullptr;
            cv::Vec3w* dst = outU16.ptr<cv::Vec3w>(y);
            for (int x = 0; x < w; ++x) {
                if (mRow && mRow[x] == 0) {
                    dst[x] = cv::Vec3w(0, 0, 0);
                } else {
                    uint16_t b = static_cast<uint16_t>(std::clamp(src[x][0] * 65535.0f + 0.5f, 1.0f, 65535.0f));
                    uint16_t g = static_cast<uint16_t>(std::clamp(src[x][1] * 65535.0f + 0.5f, 1.0f, 65535.0f));
                    uint16_t r = static_cast<uint16_t>(std::clamp(src[x][2] * 65535.0f + 0.5f, 1.0f, 65535.0f));
                    dst[x] = cv::Vec3w(b, g, r);
                }
            }
        }
    });
}

bool writePackedU16File(const std::string& path, const cv::Mat& imgU16) {
    const cv::Mat contiguous = imgU16.isContinuous() ? imgU16 : imgU16.clone();
    FILE* fp = std::fopen(path.c_str(), "wb");
    if (!fp) return false;
    const size_t totalBytes = static_cast<size_t>(contiguous.rows) * contiguous.cols * 3 * sizeof(uint16_t);
    const size_t written = std::fwrite(contiguous.data, 1, totalBytes, fp);
    const int closeRes = std::fclose(fp);
    if (written != totalBytes || closeRes != 0) {
        std::remove(path.c_str());
        return false;
    }
    return true;
}

// Updates Welford running mean/M2 and tracks max pixel value per channel (for outlier-trimmed pass 2)
void accumulateWelfordPass1(
    const cv::Mat& frame32f,
    const cv::Mat& validMask, // may be empty -> all valid
    cv::Mat& mean32f,
    cv::Mat& m2_32f,
    cv::Mat& maxU16,
    cv::Mat& countU16
) {
    const int h = frame32f.rows;
    const int w = frame32f.cols;
    const bool hasMask = !validMask.empty() && validMask.rows == h && validMask.cols == w;

    cv::parallel_for_(cv::Range(0, h), [&](const cv::Range& range) {
        for (int y = range.start; y < range.end; ++y) {
            const cv::Vec3f* src = frame32f.ptr<cv::Vec3f>(y);
            const uint8_t* mRow = hasMask ? validMask.ptr<uint8_t>(y) : nullptr;
            cv::Vec3f* meanRow = mean32f.ptr<cv::Vec3f>(y);
            cv::Vec3f* m2Row = m2_32f.ptr<cv::Vec3f>(y);
            cv::Vec3w* maxRow = maxU16.ptr<cv::Vec3w>(y);
            uint16_t* cntRow = countU16.ptr<uint16_t>(y);

            for (int x = 0; x < w; ++x) {
                if (mRow && mRow[x] == 0) continue;
                const uint16_t n = static_cast<uint16_t>(cntRow[x] + 1U);
                cntRow[x] = n;
                const float invN = 1.0f / static_cast<float>(n);
                for (int c = 0; c < 3; ++c) {
                    const float v = std::clamp(src[x][c], 0.0f, 1.0f);
                    const float delta = v - meanRow[x][c];
                    const float newMean = meanRow[x][c] + delta * invN;
                    meanRow[x][c] = newMean;
                    m2Row[x][c] += delta * (v - newMean);
                    const uint16_t vU16 = static_cast<uint16_t>(std::clamp(v * 65535.0f + 0.5f, 0.0f, 65535.0f));
                    if (n == 1U || vU16 > maxRow[x][c]) {
                        maxRow[x][c] = vU16;
                    }
                }
            }
        }
    });
}

// Computes outlier-trimmed reference mean & sigma from Pass 1 Welford stats (drops 1 brightest sample when n >= 4)
void finalizeTrimmedReference(
    cv::Mat& mean32f,
    cv::Mat& m2_32f,
    const cv::Mat& maxU16,
    const cv::Mat& countU16
) {
    const int h = mean32f.rows;
    const int w = mean32f.cols;
    constexpr float inv65535 = 1.0f / 65535.0f;

    cv::parallel_for_(cv::Range(0, h), [&](const cv::Range& range) {
        for (int y = range.start; y < range.end; ++y) {
            cv::Vec3f* meanRow = mean32f.ptr<cv::Vec3f>(y);
            cv::Vec3f* sigRow = m2_32f.ptr<cv::Vec3f>(y); // overwritten in-place with sigma
            const cv::Vec3w* maxRow = maxU16.ptr<cv::Vec3w>(y);
            const uint16_t* cntRow = countU16.ptr<uint16_t>(y);

            for (int x = 0; x < w; ++x) {
                const int n = static_cast<int>(cntRow[x]);
                if (n <= 1) {
                    sigRow[x] = cv::Vec3f(1.0f, 1.0f, 1.0f);
                    continue;
                }
                for (int c = 0; c < 3; ++c) {
                    float mu = meanRow[x][c];
                    float m2 = std::max(0.0f, sigRow[x][c]);
                    if (n >= 4) {
                        // Exact Welford downdate removing the single brightest outlier
                        const float vMax = static_cast<float>(maxRow[x][c]) * inv65535;
                        const float muTrim = (mu * n - vMax) / static_cast<float>(n - 1);
                        const float m2Trim = std::max(0.0f, m2 - (vMax - mu) * (vMax - muTrim));
                        mu = muTrim;
                        m2 = m2Trim;
                        meanRow[x][c] = mu;
                        sigRow[x][c] = std::sqrt(m2 / static_cast<float>(n - 1));
                    } else {
                        sigRow[x][c] = std::sqrt(m2 / static_cast<float>(n));
                    }
                }
            }
        }
    });
}

void accumulateClippedPass2(
    const cv::Mat& frame32f,
    const cv::Mat& validMask,
    const cv::Mat& refMean32f,
    const cv::Mat& refSigma32f,
    float kappa,
    cv::Mat& sum32f,
    cv::Mat& countU16
) {
    const int h = frame32f.rows;
    const int w = frame32f.cols;
    const bool hasMask = !validMask.empty() && validMask.rows == h && validMask.cols == w;

    cv::parallel_for_(cv::Range(0, h), [&](const cv::Range& range) {
        for (int y = range.start; y < range.end; ++y) {
            const cv::Vec3f* src = frame32f.ptr<cv::Vec3f>(y);
            const uint8_t* mRow = hasMask ? validMask.ptr<uint8_t>(y) : nullptr;
            const cv::Vec3f* muRow = refMean32f.ptr<cv::Vec3f>(y);
            const cv::Vec3f* sigRow = refSigma32f.ptr<cv::Vec3f>(y);
            cv::Vec3f* sumRow = sum32f.ptr<cv::Vec3f>(y);
            cv::Vec3w* cntRow = countU16.ptr<cv::Vec3w>(y);

            for (int x = 0; x < w; ++x) {
                if (mRow && mRow[x] == 0) continue;
                for (int c = 0; c < 3; ++c) {
                    const float v = std::clamp(src[x][c], 0.0f, 1.0f);
                    const float sig = sigRow[x][c];
                    const float limit = std::max(kappa * sig, 1e-5f);
                    if (sig <= 1e-6f || std::abs(v - muRow[x][c]) <= limit) {
                        sumRow[x][c] += v;
                        cntRow[x][c] = static_cast<uint16_t>(cntRow[x][c] + 1U);
                    }
                }
            }
        }
    });
}

} // namespace

StackResult alignAndStackSession(
    const std::vector<std::string>& rawFramePaths,
    const std::string& workDir,
    const std::string& outputTiffPath,
    const std::string& outputPreviewJpgPath,
    const StackConfig& config,
    const ProgressCallback& progressCb
) {
    StackResult res;
    const int nFrames = static_cast<int>(rawFramePaths.size());
    if (nFrames <= 0 || config.width <= 0 || config.height <= 0) {
        res.message = "Nenhum frame RAW válido ou dimensões inválidas";
        return res;
    }

    if (isStackCancelled()) {
        res.cancelled = true;
        res.message = "Empilhamento cancelado pelo usuário";
        return res;
    }

    std::error_code ec;
    std::filesystem::create_directories(workDir, ec);

    LensShadingGrid shading;
    if (config.lensShadingCols >= 2 && config.lensShadingRows >= 2 &&
        config.lensShadingMap.size() >= static_cast<size_t>(config.lensShadingCols) * config.lensShadingRows * 4) {
        shading.gains = config.lensShadingMap.data();
        shading.cols = config.lensShadingCols;
        shading.rows = config.lensShadingRows;
    }

    // Load matching Master Dark once if provided
    MasterDark masterDark;
    const MasterDark* darkPtr = nullptr;
    if (config.hasMasterDark && !config.masterDarkPath.empty()) {
        masterDark.raw16 = loadRaw16(config.masterDarkPath, config.width, config.height);
        for (int c = 0; c < 4; ++c) {
            masterDark.black[c] = config.masterDarkBlackLevel[c];
        }
        if (masterDark.valid(config.width, config.height)) {
            darkPtr = &masterDark;
            res.darkSubtracted = true;
            LOGI("Loaded master dark for subtraction: %s", config.masterDarkPath.c_str());
        } else {
            LOGW("Master dark invalid or mismatched dimensions, ignoring: %s", config.masterDarkPath.c_str());
        }
    }

    // Load matching Master Flat gain map once if provided
    MasterFlat masterFlat;
    const MasterFlat* flatPtr = nullptr;
    if (config.hasMasterFlat && !config.masterFlatPath.empty()) {
        masterFlat.gain16 = loadRaw16(config.masterFlatPath, config.width, config.height);
        if (masterFlat.valid(config.width, config.height)) {
            flatPtr = &masterFlat;
            res.flatApplied = true;
            LOGI("Loaded master flat for vignetting correction: %s", config.masterFlatPath.c_str());
        } else {
            LOGW("Master flat invalid or mismatched dimensions, ignoring: %s", config.masterFlatPath.c_str());
        }
    }

    const int refIdx = nFrames / 2;
    if (progressCb) {
        progressCb("ALIGNING", 0.02f, "Calibrando e demosaicando frame de referência...");
    }

    cv::Mat refImg = loadAndDemosaicRaw16(
        rawFramePaths[refIdx],
        config.width,
        config.height,
        config.cfaPattern,
        frameBlackLevel(config, refIdx),
        frameWhiteLevel(config, refIdx),
        shading,
        darkPtr,
        flatPtr
    );
    if (isStackCancelled()) {
        res.cancelled = true;
        res.message = "Cancelado pelo usuário";
        return res;
    }
    if (refImg.empty()) {
        res.message = "Falha ao carregar o frame RAW de referência";
        return res;
    }

    // Detect stars and measure median FWHM on the reference frame (used for both alignment and quality telemetry)
    const auto refStars = detectStars(refImg, 80);
    res.starCount = static_cast<int>(refStars.size());
    res.medianFwhmPx = computeMedianFwhm(refStars);
    LOGI("Reference frame %d/%d: detected %d stars (median FWHM=%.2f px)",
         refIdx + 1, nFrames, res.starCount, res.medianFwhmPx);

    // Fast path for single frame (no stacking needed)
    if (nFrames == 1) {
        if (progressCb) progressCb("EXPORTING", 0.70f, "Calibrando cor e exportando TIFF & preview...");
        cv::Mat fullMask(config.height, config.width, CV_8UC1, cv::Scalar(255));
        finalizeLinearColorSpace(refImg, fullMask, config.wbGainsRgb, config.colorMatrixRgb);

        if (!exportLinearTiff16(refImg, outputTiffPath) ||
            !exportAutoStretchPreviewJpeg(refImg, fullMask, outputPreviewJpgPath, config.stretchMode)) {
            res.message = "Falha ao exportar TIFF ou preview JPEG";
            return res;
        }
        if (progressCb) progressCb("DONE", 1.0f, "Foto RAW revelada com sucesso");
        res.success = true;
        res.alignedFrames = 1;
        res.skippedFrames = 0;
        res.message = "Single frame exported";
        return res;
    }

    // Decide between strip-streamed MAD/Sigma (exact, 6 bytes/px temp) and zero-temp Two-Pass
    // streaming (0 bytes temp disk) when frame count is high or available storage is tight.
    const int64_t estimatedTempBytes =
        static_cast<int64_t>(nFrames) * static_cast<int64_t>(config.width) * static_cast<int64_t>(config.height) * 6LL;
    int64_t availableBytes = -1;
    {
        std::error_code spEc;
        auto si = std::filesystem::space(workDir, spEc);
        if (!spEc) {
            availableBytes = static_cast<int64_t>(si.available);
        }
    }
    constexpr int64_t kMaxStripTempBytes = 1200LL * 1024LL * 1024LL; // 1.2 GB cap for temp files
    const bool useTwoPassStreaming =
        (estimatedTempBytes > kMaxStripTempBytes) ||
        (availableBytes > 0 && estimatedTempBytes > (availableBytes / 2));

    LOGI("Stacking %d frames (%dx%d): tempEst=%lld MB, avail=%lld MB -> mode=%s",
         nFrames, config.width, config.height,
         static_cast<long long>(estimatedTempBytes / (1024 * 1024)),
         static_cast<long long>(availableBytes / (1024 * 1024)),
         useTwoPassStreaming ? "TWO_PASS_ZERO_TEMP" : "STRIP_MAD_SIGMA");

    cv::Mat refProxy = (refStars.size() < 12) ? buildAlignmentProxy(refImg) : cv::Mat();
    cv::Mat stacked32f(config.height, config.width, CV_32FC3, cv::Scalar(0, 0, 0));
    cv::Mat combinedValidMask(config.height, config.width, CV_8UC1, cv::Scalar(0));

    int alignedCount = 1;
    int skippedCount = 0;

    if (useTwoPassStreaming) {
        // =========================================================================
        // ZERO-TEMP TWO-PASS STREAMING SIGMA CLIPPING (handles 200+ frames safely)
        // =========================================================================
        std::vector<AlignedFrameEntry> alignedEntries;
        alignedEntries.reserve(nFrames);
        alignedEntries.push_back(AlignedFrameEntry{refIdx, cv::Mat()});

        cv::Mat runMean(config.height, config.width, CV_32FC3, cv::Scalar(0, 0, 0));
        cv::Mat runM2(config.height, config.width, CV_32FC3, cv::Scalar(0, 0, 0));
        cv::Mat runMax(config.height, config.width, CV_16UC3, cv::Scalar(0, 0, 0));
        cv::Mat runCount(config.height, config.width, CV_16UC1, cv::Scalar(0));

        accumulateWelfordPass1(refImg, cv::Mat(), runMean, runM2, runMax, runCount);
        refImg.release();

        cv::Mat srcOnesMask(config.height, config.width, CV_8UC1, cv::Scalar(255));

        // Pass 1: align + Welford stats (zero disk temp)
        for (int i = 0; i < nFrames; ++i) {
            if (i == refIdx) continue;
            if (isStackCancelled()) {
                res.cancelled = true;
                res.message = "Cancelado pelo usuário";
                return res;
            }
            const float prog = 0.05f + 0.45f * (static_cast<float>(i) / static_cast<float>(nFrames));
            if (progressCb) {
                progressCb("ALIGNING", prog,
                           "Passo 1/2: Alinhando frame " + std::to_string(i + 1) + "/" + std::to_string(nFrames));
            }

            cv::Mat frame = loadAndDemosaicRaw16(
                rawFramePaths[i], config.width, config.height, config.cfaPattern,
                frameBlackLevel(config, i), frameWhiteLevel(config, i), shading, darkPtr, flatPtr
            );
            if (isStackCancelled()) {
                res.cancelled = true;
                res.message = "Cancelado pelo usuário";
                return res;
            }
            if (frame.empty()) {
                ++skippedCount;
                continue;
            }

            cv::Mat H;
            int inliers = 0;
            bool ok = false;
            if (refStars.size() >= 6) {
                const auto stars = detectStars(frame, 80);
                ok = computeHomographyTriangleRansac(stars, refStars, config.width, config.height, H, inliers);
            }
            if (!ok && !refProxy.empty()) {
                cv::Mat srcProxy = buildAlignmentProxy(frame);
                ok = computeTranslationFallback(srcProxy, refProxy, config.width, config.height, H);
            }
            if (!ok) {
                LOGW("Frame %d could not be aligned, skipping", i);
                ++skippedCount;
                continue;
            }

            cv::Mat warpedF32;
            cv::warpPerspective(frame, warpedF32, H, cv::Size(config.width, config.height),
                                cv::INTER_LINEAR, cv::BORDER_CONSTANT, cv::Scalar(0, 0, 0));
            frame.release();

            cv::Mat warpedMask;
            cv::warpPerspective(srcOnesMask, warpedMask, H, cv::Size(config.width, config.height),
                                cv::INTER_NEAREST, cv::BORDER_CONSTANT, cv::Scalar(0));

            accumulateWelfordPass1(warpedF32, warpedMask, runMean, runM2, runMax, runCount);
            alignedEntries.push_back(AlignedFrameEntry{i, H});
            ++alignedCount;
        }
        refProxy.release();

        // Compute trimmed reference mean & sigma (in-place in runMean, runM2)
        finalizeTrimmedReference(runMean, runM2, runMax, runCount);
        runMax.release();

        // Pass 2: reload aligned frames and accumulate sigma-clipped mean
        cv::Mat clippedSum(config.height, config.width, CV_32FC3, cv::Scalar(0, 0, 0));
        cv::Mat clippedCount(config.height, config.width, CV_16UC3, cv::Scalar(0, 0, 0));
        const int totalAligned = static_cast<int>(alignedEntries.size());

        for (int idx = 0; idx < totalAligned; ++idx) {
            if (isStackCancelled()) {
                res.cancelled = true;
                res.message = "Cancelado pelo usuário";
                return res;
            }
            const auto& entry = alignedEntries[idx];
            const float prog = 0.50f + 0.40f * (static_cast<float>(idx) / static_cast<float>(std::max(1, totalAligned)));
            if (progressCb) {
                progressCb("STACKING", prog,
                           "Passo 2/2: Empilhando frame " + std::to_string(idx + 1) + "/" + std::to_string(totalAligned));
            }

            cv::Mat frame = loadAndDemosaicRaw16(
                rawFramePaths[entry.frameIdx], config.width, config.height, config.cfaPattern,
                frameBlackLevel(config, entry.frameIdx), frameWhiteLevel(config, entry.frameIdx),
                shading, darkPtr, flatPtr
            );
            if (frame.empty()) continue;

            if (entry.H.empty()) {
                accumulateClippedPass2(frame, cv::Mat(), runMean, runM2, config.sigmaKappa, clippedSum, clippedCount);
            } else {
                cv::Mat warpedF32;
                cv::warpPerspective(frame, warpedF32, entry.H, cv::Size(config.width, config.height),
                                    cv::INTER_LINEAR, cv::BORDER_CONSTANT, cv::Scalar(0, 0, 0));
                frame.release();

                cv::Mat warpedMask;
                cv::warpPerspective(srcOnesMask, warpedMask, entry.H, cv::Size(config.width, config.height),
                                    cv::INTER_NEAREST, cv::BORDER_CONSTANT, cv::Scalar(0));
                accumulateClippedPass2(warpedF32, warpedMask, runMean, runM2, config.sigmaKappa, clippedSum, clippedCount);
            }
        }
        srcOnesMask.release();
        runM2.release();

        // Finalize stacked32f and combinedValidMask
        cv::parallel_for_(cv::Range(0, config.height), [&](const cv::Range& range) {
            for (int y = range.start; y < range.end; ++y) {
                const cv::Vec3f* sumRow = clippedSum.ptr<cv::Vec3f>(y);
                const cv::Vec3w* cCntRow = clippedCount.ptr<cv::Vec3w>(y);
                const cv::Vec3f* muRow = runMean.ptr<cv::Vec3f>(y);
                const uint16_t* p1Cnt = runCount.ptr<uint16_t>(y);
                cv::Vec3f* outRow = stacked32f.ptr<cv::Vec3f>(y);
                uint8_t* mRow = combinedValidMask.ptr<uint8_t>(y);

                for (int x = 0; x < config.width; ++x) {
                    if (p1Cnt[x] == 0) continue;
                    mRow[x] = 255;
                    for (int c = 0; c < 3; ++c) {
                        if (cCntRow[x][c] > 0) {
                            outRow[x][c] = sumRow[x][c] / static_cast<float>(cCntRow[x][c]);
                        } else {
                            outRow[x][c] = muRow[x][c];
                        }
                    }
                }
            }
        });
    } else {
        // =========================================================================
        // STRIP-STREAMED EXACT ITERATIVE MAD/SIGMA CLIPPING (6 B/px, parallelized)
        // =========================================================================
        std::vector<std::string> warpedTempFiles;
        warpedTempFiles.reserve(nFrames);
        TempCleaner cleaner{warpedTempFiles};

        // Write reference frame directly to temp slot 0
        {
            cv::Mat refU16;
            encodeWarpedToSentinelU16(refImg, cv::Mat(), refU16);
            const std::string refPath = workDir + "/warped_ref.u16";
            if (!writePackedU16File(refPath, refU16)) {
                res.message = "Falha ao gravar buffer temporário de referência (disco cheio?)";
                return res;
            }
            warpedTempFiles.push_back(refPath);
        }
        refImg.release();

        cv::Mat srcOnesMask(config.height, config.width, CV_8UC1, cv::Scalar(255));
        for (int i = 0; i < nFrames; ++i) {
            if (i == refIdx) continue;
            if (isStackCancelled()) {
                res.cancelled = true;
                res.message = "Cancelado pelo usuário";
                return res;
            }

            const float prog = 0.05f + 0.50f * (static_cast<float>(i) / static_cast<float>(nFrames));
            if (progressCb) {
                progressCb("ALIGNING", prog, "Alinhando frame " + std::to_string(i + 1) + "/" + std::to_string(nFrames));
            }

            cv::Mat frame = loadAndDemosaicRaw16(
                rawFramePaths[i], config.width, config.height, config.cfaPattern,
                frameBlackLevel(config, i), frameWhiteLevel(config, i), shading, darkPtr, flatPtr
            );
            if (isStackCancelled()) {
                res.cancelled = true;
                res.message = "Cancelado pelo usuário";
                return res;
            }
            if (frame.empty()) {
                ++skippedCount;
                continue;
            }

            cv::Mat H;
            int inliers = 0;
            bool ok = false;

            if (refStars.size() >= 6) {
                const auto stars = detectStars(frame, 80);
                ok = computeHomographyTriangleRansac(stars, refStars, config.width, config.height, H, inliers);
            }
            if (!ok && !refProxy.empty()) {
                cv::Mat srcProxy = buildAlignmentProxy(frame);
                ok = computeTranslationFallback(srcProxy, refProxy, config.width, config.height, H);
            }
            if (!ok) {
                LOGW("Frame %d could not be aligned, skipping", i);
                ++skippedCount;
                continue;
            }

            cv::Mat warpedF32;
            cv::warpPerspective(frame, warpedF32, H, cv::Size(config.width, config.height),
                                cv::INTER_LINEAR, cv::BORDER_CONSTANT, cv::Scalar(0, 0, 0));
            frame.release();

            cv::Mat warpedMask;
            cv::warpPerspective(srcOnesMask, warpedMask, H, cv::Size(config.width, config.height),
                                cv::INTER_NEAREST, cv::BORDER_CONSTANT, cv::Scalar(0));

            cv::Mat warpedU16;
            encodeWarpedToSentinelU16(warpedF32, warpedMask, warpedU16);
            warpedF32.release();
            warpedMask.release();

            const std::string imgPath = workDir + "/warped_" + std::to_string(i) + ".u16";
            if (!writePackedU16File(imgPath, warpedU16)) {
                res.message = "Falha ao gravar arquivo temporário (disco cheio?)";
                return res;
            }
            warpedTempFiles.push_back(imgPath);
            ++alignedCount;
        }
        srcOnesMask.release();
        refProxy.release();

        // Pass 2: Horizontal strip-streamed iterative MAD/Sigma Clipping (parallelized with cv::parallel_for_)
        const int nValid = static_cast<int>(warpedTempFiles.size());
        const int64_t bytesPerRowAllFrames = static_cast<int64_t>(nValid) * config.width * 6LL;
        constexpr int64_t maxStripRamBytes = 64LL * 1024LL * 1024LL;
        const int stripHeight = std::clamp(
            static_cast<int>(maxStripRamBytes / std::max<int64_t>(1, bytesPerRowAllFrames)),
            8,
            128
        );
        LOGI("Sigma clipping %d aligned frames in strips of %d rows (parallel)", nValid, stripHeight);

        std::vector<FILE*> imgStreams(nValid, nullptr);
        auto closeStreams = [&]() {
            for (FILE*& fp : imgStreams) {
                if (fp) {
                    std::fclose(fp);
                    fp = nullptr;
                }
            }
        };

        for (int f = 0; f < nValid; ++f) {
            imgStreams[f] = std::fopen(warpedTempFiles[f].c_str(), "rb");
            if (!imgStreams[f]) {
                closeStreams();
                res.message = "Falha ao reabrir arquivos temporários para empilhamento";
                return res;
            }
        }

        std::vector<std::vector<uint16_t>> stripImgs(nValid);
        constexpr float inv65535 = 1.0f / 65535.0f;

        for (int y0 = 0; y0 < config.height; y0 += stripHeight) {
            if (isStackCancelled()) {
                closeStreams();
                res.cancelled = true;
                res.message = "Cancelado pelo usuário";
                return res;
            }

            const int rows = std::min(stripHeight, config.height - y0);
            const float prog = 0.55f + 0.35f * (static_cast<float>(y0) / static_cast<float>(config.height));
            if (progressCb) {
                progressCb("STACKING", prog, "Empilhando linhas " + std::to_string(y0) + "-" + std::to_string(y0 + rows));
            }

            const size_t pxCount = static_cast<size_t>(rows) * config.width;
            const size_t sampleCount = pxCount * 3;
            for (int f = 0; f < nValid; ++f) {
                stripImgs[f].resize(sampleCount);
                const size_t got = std::fread(stripImgs[f].data(), sizeof(uint16_t), sampleCount, imgStreams[f]);
                if (got != sampleCount) {
                    closeStreams();
                    res.message = "Leitura incompleta de arquivo temporário durante empilhamento";
                    return res;
                }
            }

            cv::parallel_for_(cv::Range(0, rows), [&](const cv::Range& range) {
                std::vector<float> colB, colG, colR, scratch;
                colB.reserve(nValid);
                colG.reserve(nValid);
                colR.reserve(nValid);
                scratch.reserve(nValid);

                for (int r = range.start; r < range.end; ++r) {
                    if (isStackCancelled()) return;
                    cv::Vec3f* outRow = stacked32f.ptr<cv::Vec3f>(y0 + r);
                    uint8_t* maskRow = combinedValidMask.ptr<uint8_t>(y0 + r);
                    const size_t rowOffset = static_cast<size_t>(r) * config.width;

                    for (int x = 0; x < config.width; ++x) {
                        const size_t cIdx = (rowOffset + x) * 3;
                        colB.clear();
                        colG.clear();
                        colR.clear();

                        for (int f = 0; f < nValid; ++f) {
                            const uint16_t b = stripImgs[f][cIdx];
                            const uint16_t g = stripImgs[f][cIdx + 1];
                            const uint16_t rd = stripImgs[f][cIdx + 2];
                            if ((b | g | rd) != 0U) {
                                colB.push_back(static_cast<float>(b) * inv65535);
                                colG.push_back(static_cast<float>(g) * inv65535);
                                colR.push_back(static_cast<float>(rd) * inv65535);
                            }
                        }

                        if (!colB.empty()) {
                            outRow[x][0] = sigmaClippedMean(colB, scratch, config.sigmaKappa, config.sigmaIterations);
                            outRow[x][1] = sigmaClippedMean(colG, scratch, config.sigmaKappa, config.sigmaIterations);
                            outRow[x][2] = sigmaClippedMean(colR, scratch, config.sigmaKappa, config.sigmaIterations);
                            maskRow[x] = 255;
                        }
                    }
                }
            });
        }

        closeStreams();
    }

    if (isStackCancelled()) {
        res.cancelled = true;
        res.message = "Cancelado pelo usuário";
        return res;
    }

    if (progressCb) {
        progressCb("EXPORTING", 0.91f, "Calibrando cores D65 e gerando TIFF 16-bit + preview...");
    }

    // Remove negative-noise pedestal and convert white-balanced Camera RGB -> Linear sRGB
    finalizeLinearColorSpace(stacked32f, combinedValidMask, config.wbGainsRgb, config.colorMatrixRgb);

    if (!exportLinearTiff16(stacked32f, outputTiffPath)) {
        res.message = "Falha ao gravar stacked_linear.tiff";
        return res;
    }
    if (!exportAutoStretchPreviewJpeg(stacked32f, combinedValidMask, outputPreviewJpgPath, config.stretchMode)) {
        res.message = "Falha ao gravar preview_stretched.jpg";
        return res;
    }

    if (progressCb) {
        progressCb("DONE", 1.0f, "Empilhamento concluído");
    }

    res.success = true;
    res.alignedFrames = alignedCount;
    res.skippedFrames = skippedCount;
    res.message = "Stacked " + std::to_string(alignedCount) + " frames (" + std::to_string(skippedCount) + " skipped)";
    return res;
}

} // namespace astro
