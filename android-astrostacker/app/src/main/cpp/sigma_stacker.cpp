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
#include <opencv2/imgproc.hpp>

#define LOG_TAG "AstroSigmaStacker"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace astro {

namespace {

struct TempFrameFiles {
    std::string imagePath; // CV_16UC3 packed BGR (pedestal-shifted)
    std::string maskPath;  // CV_8UC1 valid mask
};

struct TempCleaner {
    std::vector<TempFrameFiles>& files;
    ~TempCleaner() {
        std::error_code ec;
        for (const auto& f : files) {
            if (!f.imagePath.empty()) std::filesystem::remove(f.imagePath, ec);
            if (!f.maskPath.empty()) std::filesystem::remove(f.maskPath, ec);
        }
    }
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
        res.message = "No RAW frames or invalid sensor dimensions";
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
        shading
    );
    if (refImg.empty()) {
        res.message = "Failed to load reference RAW frame";
        return res;
    }

    // Fast path for single frame (no stacking needed)
    if (nFrames == 1) {
        if (progressCb) progressCb("EXPORTING", 0.70f, "Calibrando cor e exportando TIFF & preview...");
        cv::Mat fullMask(config.height, config.width, CV_8UC1, cv::Scalar(255));
        finalizeLinearColorSpace(refImg, fullMask, config.wbGainsRgb, config.colorMatrixRgb);

        if (!exportLinearTiff16(refImg, outputTiffPath) ||
            !exportAutoStretchPreviewJpeg(refImg, fullMask, outputPreviewJpgPath, config.stretchMode)) {
            res.message = "Failed to export TIFF or JPEG preview";
            return res;
        }
        if (progressCb) progressCb("DONE", 1.0f, "Foto RAW revelada com sucesso");
        res.success = true;
        res.alignedFrames = 1;
        res.skippedFrames = 0;
        res.message = "Single frame exported";
        return res;
    }

    const auto refStars = detectStars(refImg, 80);
    cv::Mat refProxy = (refStars.size() < 12) ? buildAlignmentProxy(refImg) : cv::Mat();
    LOGI("Reference frame %d/%d: detected %zu stars", refIdx + 1, nFrames, refStars.size());

    std::vector<TempFrameFiles> warpedTempFiles;
    warpedTempFiles.reserve(nFrames);
    TempCleaner cleaner{warpedTempFiles};

    // Write reference frame directly to temp slot 0
    {
        cv::Mat refU16;
        refImg.convertTo(refU16, CV_16UC3, 65535.0);
        if (!refU16.isContinuous()) refU16 = refU16.clone();
        cv::Mat onesMask(config.height, config.width, CV_8UC1, cv::Scalar(255));

        TempFrameFiles tf{
            workDir + "/warped_ref.u16",
            workDir + "/mask_ref.u8"
        };
        FILE* fImg = std::fopen(tf.imagePath.c_str(), "wb");
        FILE* fMsk = std::fopen(tf.maskPath.c_str(), "wb");
        if (!fImg || !fMsk) {
            if (fImg) std::fclose(fImg);
            if (fMsk) std::fclose(fMsk);
            res.message = "Unable to create temporary aligned buffers";
            return res;
        }
        std::fwrite(refU16.data, 1, static_cast<size_t>(config.width) * config.height * 6, fImg);
        std::fwrite(onesMask.data, 1, static_cast<size_t>(config.width) * config.height, fMsk);
        std::fclose(fImg);
        std::fclose(fMsk);
        warpedTempFiles.push_back(tf);
    }
    refImg.release();

    int alignedCount = 1;
    int skippedCount = 0;

    // Pass 1: sequentially calibrate, demosaic, align, warp, and stream to disk
    cv::Mat srcOnesMask(config.height, config.width, CV_8UC1, cv::Scalar(255));
    for (int i = 0; i < nFrames; ++i) {
        if (i == refIdx) continue;

        const float prog = 0.05f + 0.50f * (static_cast<float>(i) / static_cast<float>(nFrames));
        if (progressCb) {
            progressCb("ALIGNING", prog, "Alinhando frame " + std::to_string(i + 1) + "/" + std::to_string(nFrames));
        }

        cv::Mat frame = loadAndDemosaicRaw16(
            rawFramePaths[i],
            config.width,
            config.height,
            config.cfaPattern,
            frameBlackLevel(config, i),
            frameWhiteLevel(config, i),
            shading
        );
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

        // Verified phase-correlation fallback for Moon / landscape / low-star scenes
        if (!ok && !refProxy.empty()) {
            cv::Mat srcProxy = buildAlignmentProxy(frame);
            ok = computeTranslationFallback(srcProxy, refProxy, config.width, config.height, H);
        }

        if (!ok) {
            LOGE("Frame %d could not be aligned, skipping", i);
            ++skippedCount;
            continue;
        }

        cv::Mat warpedF32;
        cv::warpPerspective(frame, warpedF32, H, cv::Size(config.width, config.height),
                            cv::INTER_LINEAR, cv::BORDER_CONSTANT, cv::Scalar(0, 0, 0));
        frame.release();

        cv::Mat warpedU16;
        warpedF32.convertTo(warpedU16, CV_16UC3, 65535.0);
        warpedF32.release();
        if (!warpedU16.isContinuous()) warpedU16 = warpedU16.clone();

        cv::Mat warpedMask;
        cv::warpPerspective(srcOnesMask, warpedMask, H, cv::Size(config.width, config.height),
                            cv::INTER_NEAREST, cv::BORDER_CONSTANT, cv::Scalar(0));
        if (!warpedMask.isContinuous()) warpedMask = warpedMask.clone();

        TempFrameFiles tf{
            workDir + "/warped_" + std::to_string(i) + ".u16",
            workDir + "/mask_" + std::to_string(i) + ".u8"
        };
        FILE* fImg = std::fopen(tf.imagePath.c_str(), "wb");
        FILE* fMsk = std::fopen(tf.maskPath.c_str(), "wb");
        if (!fImg || !fMsk) {
            if (fImg) std::fclose(fImg);
            if (fMsk) std::fclose(fMsk);
            ++skippedCount;
            continue;
        }
        const size_t imgBytes = static_cast<size_t>(config.width) * config.height * 6;
        const size_t mskBytes = static_cast<size_t>(config.width) * config.height;
        const size_t w1 = std::fwrite(warpedU16.data, 1, imgBytes, fImg);
        const size_t w2 = std::fwrite(warpedMask.data, 1, mskBytes, fMsk);
        std::fclose(fImg);
        std::fclose(fMsk);

        if (w1 == imgBytes && w2 == mskBytes) {
            warpedTempFiles.push_back(tf);
            ++alignedCount;
        } else {
            ++skippedCount;
        }
    }
    srcOnesMask.release();
    refProxy.release();

    // Pass 2: Horizontal strip-streamed iterative MAD/Sigma Clipping (peak strip RAM <= 64 MB)
    const int nValid = static_cast<int>(warpedTempFiles.size());
    const int64_t bytesPerRowAllFrames = static_cast<int64_t>(nValid) * config.width * 7LL;
    constexpr int64_t maxStripRamBytes = 64LL * 1024LL * 1024LL;
    const int stripHeight = std::clamp(
        static_cast<int>(maxStripRamBytes / std::max<int64_t>(1, bytesPerRowAllFrames)),
        8,
        128
    );
    LOGI("Sigma clipping %d aligned frames in strips of %d rows", nValid, stripHeight);

    std::vector<FILE*> imgStreams(nValid, nullptr);
    std::vector<FILE*> mskStreams(nValid, nullptr);
    for (int f = 0; f < nValid; ++f) {
        imgStreams[f] = std::fopen(warpedTempFiles[f].imagePath.c_str(), "rb");
        mskStreams[f] = std::fopen(warpedTempFiles[f].maskPath.c_str(), "rb");
        if (!imgStreams[f] || !mskStreams[f]) {
            for (FILE* fp : imgStreams) if (fp) std::fclose(fp);
            for (FILE* fp : mskStreams) if (fp) std::fclose(fp);
            res.message = "Failed reopening temporary aligned strip streams";
            return res;
        }
    }

    cv::Mat stacked32f(config.height, config.width, CV_32FC3, cv::Scalar(0, 0, 0));
    cv::Mat combinedValidMask(config.height, config.width, CV_8UC1, cv::Scalar(0));

    std::vector<std::vector<uint16_t>> stripImgs(nValid);
    std::vector<std::vector<uint8_t>> stripMasks(nValid);
    std::vector<float> colB(nValid), colG(nValid), colR(nValid), scratch(nValid);
    constexpr float inv65535 = 1.0f / 65535.0f;

    for (int y0 = 0; y0 < config.height; y0 += stripHeight) {
        const int rows = std::min(stripHeight, config.height - y0);
        const float prog = 0.55f + 0.35f * (static_cast<float>(y0) / static_cast<float>(config.height));
        if (progressCb) {
            progressCb("STACKING", prog, "Empilhando linhas " + std::to_string(y0) + "-" + std::to_string(y0 + rows));
        }

        const size_t pxCount = static_cast<size_t>(rows) * config.width;
        for (int f = 0; f < nValid; ++f) {
            stripImgs[f].resize(pxCount * 3);
            stripMasks[f].resize(pxCount);
            std::fread(stripImgs[f].data(), sizeof(uint16_t), pxCount * 3, imgStreams[f]);
            std::fread(stripMasks[f].data(), sizeof(uint8_t), pxCount, mskStreams[f]);
        }

        for (int r = 0; r < rows; ++r) {
            cv::Vec3f* outRow = stacked32f.ptr<cv::Vec3f>(y0 + r);
            uint8_t* maskRow = combinedValidMask.ptr<uint8_t>(y0 + r);
            const size_t rowOffset = static_cast<size_t>(r) * config.width;

            for (int x = 0; x < config.width; ++x) {
                const size_t idx = rowOffset + x;
                colB.clear();
                colG.clear();
                colR.clear();

                for (int f = 0; f < nValid; ++f) {
                    if (stripMasks[f][idx] != 0) {
                        const size_t cIdx = idx * 3;
                        colB.push_back(static_cast<float>(stripImgs[f][cIdx]) * inv65535);
                        colG.push_back(static_cast<float>(stripImgs[f][cIdx + 1]) * inv65535);
                        colR.push_back(static_cast<float>(stripImgs[f][cIdx + 2]) * inv65535);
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
    }

    for (FILE* fp : imgStreams) std::fclose(fp);
    for (FILE* fp : mskStreams) std::fclose(fp);

    if (progressCb) {
        progressCb("EXPORTING", 0.91f, "Calibrando cores D65 e gerando TIFF 16-bit + preview...");
    }

    // Remove negative-noise pedestal and convert white-balanced Camera RGB -> Linear sRGB
    finalizeLinearColorSpace(stacked32f, combinedValidMask, config.wbGainsRgb, config.colorMatrixRgb);

    if (!exportLinearTiff16(stacked32f, outputTiffPath)) {
        res.message = "Failed writing stacked_linear.tiff";
        return res;
    }
    if (!exportAutoStretchPreviewJpeg(stacked32f, combinedValidMask, outputPreviewJpgPath, config.stretchMode)) {
        res.message = "Failed writing preview_stretched.jpg";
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
