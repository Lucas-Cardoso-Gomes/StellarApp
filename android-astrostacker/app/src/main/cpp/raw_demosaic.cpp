#include "raw_demosaic.hpp"

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <vector>
#include <android/log.h>
#include <opencv2/core/utility.hpp>
#include <opencv2/imgproc.hpp>

#define LOG_TAG "AstroRawDemosaic"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace astro {

namespace {

std::atomic<bool> g_stackCancel{false};

// Maps (cfaPattern, rowParity, colParity) -> Android LensShadingMap channel index:
//   0 = R, 1 = G_even (green on R row), 2 = G_odd (green on B row), 3 = B
inline int shadingChannelIndex(int cfaPattern, int yParity, int xParity) {
    static constexpr int kMap[4][4] = {
        // (y=0,x=0), (y=0,x=1), (y=1,x=0), (y=1,x=1)
        {0, 1, 2, 3}, // 0: RGGB
        {1, 0, 3, 2}, // 1: GRBG
        {2, 3, 0, 1}, // 2: GBRG
        {3, 2, 1, 0}  // 3: BGGR
    };
    const int p = (cfaPattern >= 0 && cfaPattern <= 3) ? cfaPattern : 0;
    return kMap[p][(yParity << 1) | xParity];
}

inline float sampleShadingGain(
    const LensShadingGrid& grid,
    float gx,
    float gy,
    int chIdx
) {
    const int x0 = std::clamp(static_cast<int>(gx), 0, grid.cols - 1);
    const int y0 = std::clamp(static_cast<int>(gy), 0, grid.rows - 1);
    const int x1 = std::min(x0 + 1, grid.cols - 1);
    const int y1 = std::min(y0 + 1, grid.rows - 1);
    const float fx = gx - static_cast<float>(x0);
    const float fy = gy - static_cast<float>(y0);

    const float g00 = grid.gains[(y0 * grid.cols + x0) * 4 + chIdx];
    const float g10 = grid.gains[(y0 * grid.cols + x1) * 4 + chIdx];
    const float g01 = grid.gains[(y1 * grid.cols + x0) * 4 + chIdx];
    const float g11 = grid.gains[(y1 * grid.cols + x1) * 4 + chIdx];

    const float top = g00 + fx * (g10 - g00);
    const float bot = g01 + fx * (g11 - g01);
    const float val = top + fy * (bot - top);
    return std::clamp(val, 1.0f, 3.5f);
}

/**
 * Removes isolated single-pixel sensor hot pixels and stuck dead pixels directly
 * in the Bayer plane BEFORE demosaicing, while preserving all real multi-pixel stars.
 *
 * Physics: A real star imaged through a smartphone lens has an optical PSF >= 1.5-2.5px,
 * so it also elevates its immediate cross-color neighbors (x+-1, y) and (x, y+-1) above
 * their local same-color surroundings. A silicon hot pixel leaks dark current into a
 * single photodiode only, leaving immediate neighbors at sky background.
 */
void removeBayerHotPixels(cv::Mat& bayer16) {
    const int h = bayer16.rows;
    const int w = bayer16.cols;
    if (h < 6 || w < 6) return;

    struct Patch {
        int y;
        int x;
        uint16_t replacement;
    };
    std::vector<Patch> patches;
    patches.reserve(4096);

    for (int y = 2; y < h - 2; ++y) {
        const uint16_t* rowM2 = bayer16.ptr<uint16_t>(y - 2);
        const uint16_t* rowM1 = bayer16.ptr<uint16_t>(y - 1);
        const uint16_t* row0  = bayer16.ptr<uint16_t>(y);
        const uint16_t* rowP1 = bayer16.ptr<uint16_t>(y + 1);
        const uint16_t* rowP2 = bayer16.ptr<uint16_t>(y + 2);

        for (int x = 2; x < w - 2; ++x) {
            const int v = row0[x];
            const int s0 = rowM2[x];
            const int s1 = rowP2[x];
            const int s2 = row0[x - 2];
            const int s3 = row0[x + 2];

            const int sMax = std::max(std::max(s0, s1), std::max(s2, s3));
            const int sMin = std::min(std::min(s0, s1), std::min(s2, s3));

            // Fast path: 99.9% of pixels fall inside or near same-color neighbors
            if (v <= sMax + 450 && v + 900 >= sMin) {
                continue;
            }

            // Middle-two average (robust median of 4 same-color neighbors)
            const int sMed = (s0 + s1 + s2 + s3 - sMax - sMin) / 2;

            if (v > sMax + 450) {
                const int spike = v - sMed;
                const int localSpread = std::max(sMax - sMed, 150);
                if (spike > 3 * localSpread) {
                    // Verify immediate cross-color neighbors are NOT also elevated (real star check)
                    const int cHCenter = (static_cast<int>(row0[x - 1]) + static_cast<int>(row0[x + 1])) / 2;
                    const int cHRef = (
                        static_cast<int>(rowM2[x - 1]) + static_cast<int>(rowP2[x - 1]) +
                        static_cast<int>(rowM2[x + 1]) + static_cast<int>(rowP2[x + 1])
                    ) / 4;
                    const int excessH = std::max(0, cHCenter - cHRef);

                    const int cVCenter = (static_cast<int>(rowM1[x]) + static_cast<int>(rowP1[x])) / 2;
                    const int cVRef = (
                        static_cast<int>(rowM1[x - 2]) + static_cast<int>(rowM1[x + 2]) +
                        static_cast<int>(rowP1[x - 2]) + static_cast<int>(rowP1[x + 2])
                    ) / 4;
                    const int excessV = std::max(0, cVCenter - cVRef);

                    const int crossExcess = std::max(excessH, excessV);
                    // Only replace if adjacent photodiodes show negligible optical PSF spill
                    if (crossExcess * 10 < spike) {
                        patches.push_back(Patch{y, x, static_cast<uint16_t>(std::clamp(sMed, 0, 65535))});
                    }
                }
            } else if (v + 900 < sMin) {
                // Isolated stuck/dead dark pixel
                const int drop = sMed - v;
                if (drop > 3 * std::max(sMax - sMin, 200)) {
                    patches.push_back(Patch{y, x, static_cast<uint16_t>(std::clamp(sMed, 0, 65535))});
                }
            }
        }
    }

    for (const auto& p : patches) {
        bayer16.at<uint16_t>(p.y, p.x) = p.replacement;
    }

    if (!patches.empty()) {
        LOGI("Filtered %zu Bayer hot/dead pixels prior to demosaicing", patches.size());
    }
}

} // namespace

void requestStackCancel() { g_stackCancel.store(true); }
void resetStackCancel() { g_stackCancel.store(false); }
bool isStackCancelled() { return g_stackCancel.load(); }

cv::Mat loadRaw16(const std::string& path, int width, int height) {
    if (width <= 0 || height <= 0) return {};
    FILE* fp = std::fopen(path.c_str(), "rb");
    if (!fp) {
        LOGE("Cannot open RAW file: %s", path.c_str());
        return {};
    }
    cv::Mat raw16(height, width, CV_16UC1);
    const size_t expectedBytes = static_cast<size_t>(width) * static_cast<size_t>(height) * sizeof(uint16_t);
    const size_t readBytes = std::fread(raw16.data, 1, expectedBytes, fp);
    std::fclose(fp);
    if (readBytes != expectedBytes) {
        LOGE("Short read on %s: %zu / %zu", path.c_str(), readBytes, expectedBytes);
        return {};
    }
    return raw16;
}

bool buildMasterDarkRaw16(
    const std::vector<std::string>& darkPaths,
    int width,
    int height,
    const std::string& outPath,
    std::string& errorMessage
) {
    const int n = static_cast<int>(darkPaths.size());
    if (n <= 0 || width <= 0 || height <= 0) {
        errorMessage = "Nenhum dark válido";
        return false;
    }
    std::vector<FILE*> streams(n, nullptr);
    auto closeAll = [&]() {
        for (FILE*& fp : streams) {
            if (fp) std::fclose(fp);
            fp = nullptr;
        }
    };
    for (int i = 0; i < n; ++i) {
        streams[i] = std::fopen(darkPaths[i].c_str(), "rb");
        if (!streams[i]) {
            closeAll();
            errorMessage = "Não foi possível abrir " + darkPaths[i];
            return false;
        }
    }
    FILE* out = std::fopen(outPath.c_str(), "wb");
    if (!out) {
        closeAll();
        errorMessage = "Não foi possível criar " + outPath;
        return false;
    }

    const int64_t bytesPerRowAll = static_cast<int64_t>(n) * width * 2LL;
    const int stripRows = std::clamp(static_cast<int>((48LL * 1024 * 1024) / std::max<int64_t>(1, bytesPerRowAll)), 1, 256);
    std::vector<std::vector<uint16_t>> strips(n);
    std::vector<uint16_t> outStrip;
    bool ok = true;

    for (int y0 = 0; y0 < height && ok; y0 += stripRows) {
        if (isStackCancelled()) {
            errorMessage = "Cancelado";
            ok = false;
            break;
        }
        const int rows = std::min(stripRows, height - y0);
        const size_t px = static_cast<size_t>(rows) * width;
        for (int i = 0; i < n; ++i) {
            strips[i].resize(px);
            if (std::fread(strips[i].data(), sizeof(uint16_t), px, streams[i]) != px) {
                errorMessage = "Leitura incompleta do dark " + darkPaths[i];
                ok = false;
                break;
            }
        }
        if (!ok) break;
        outStrip.assign(px, 0);
        cv::parallel_for_(cv::Range(0, rows), [&](const cv::Range& range) {
            std::vector<uint16_t> vals(n);
            for (int r = range.start; r < range.end; ++r) {
                const size_t base = static_cast<size_t>(r) * width;
                for (int x = 0; x < width; ++x) {
                    const size_t idx = base + x;
                    for (int i = 0; i < n; ++i) vals[i] = strips[i][idx];
                    const int mid = n / 2;
                    std::nth_element(vals.begin(), vals.begin() + mid, vals.end());
                    uint32_t med = vals[mid];
                    if ((n & 1) == 0 && n >= 2) {
                        const uint16_t lower = *std::max_element(vals.begin(), vals.begin() + mid);
                        med = (med + lower + 1U) / 2U;
                    }
                    outStrip[idx] = static_cast<uint16_t>(med);
                }
            }
        });
        if (std::fwrite(outStrip.data(), sizeof(uint16_t), px, out) != px) {
            errorMessage = "Falha ao gravar master dark (disco cheio?)";
            ok = false;
        }
    }
    closeAll();
    if (std::fclose(out) != 0) ok = false;
    if (!ok) std::remove(outPath.c_str());
    return ok;
}

namespace {

float computeQuantileInPlace(std::vector<float>& v, float q) {
    if (v.empty()) return 0.0f;
    const size_t idx = static_cast<size_t>(std::clamp(q, 0.0f, 1.0f) * static_cast<float>(v.size() - 1));
    std::nth_element(v.begin(), v.begin() + idx, v.end());
    return v[idx];
}

void resolveEffectiveRawLevels(
    const cv::Mat& raw16,
    const float inBlack[4],
    float inWhite,
    float outBlack[4],
    float& outWhite
) {
    const int h = raw16.rows;
    const int w = raw16.cols;
    uint16_t sampledMax = 0;
    uint16_t sampledMin = 65535;
    for (int y = 0; y < h; y += 4) {
        const uint16_t* row = raw16.ptr<uint16_t>(y);
        for (int x = 0; x < w; x += 4) {
            const uint16_t v = row[x];
            if (v > sampledMax) sampledMax = v;
            if (v < sampledMin) sampledMin = v;
        }
    }

    outWhite = std::max(255.0f, inWhite);
    for (int c = 0; c < 4; ++c) outBlack[c] = inBlack[c];

    if (static_cast<float>(sampledMax) > outWhite * 1.15f) {
        const float prevWhite = outWhite;
        if (sampledMax <= 4095) {
            outWhite = 4095.0f;
        } else if (sampledMax <= 16383) {
            outWhite = 16383.0f;
        } else {
            outWhite = 65535.0f;
        }
        const float ratio = (outWhite + 1.0f) / (prevWhite + 1.0f);
        const float maxBl = std::max(std::max(outBlack[0], outBlack[1]), std::max(outBlack[2], outBlack[3]));
        if (maxBl > 0.0f && static_cast<float>(sampledMin) >= maxBl * ratio * 0.65f) {
            for (int c = 0; c < 4; ++c) outBlack[c] *= ratio;
        }
    }
}

} // namespace

bool measureRawFlatExposure(
    const std::string& rawPath,
    int width,
    int height,
    const float blackLevel[4],
    float whiteLevel,
    float& outCenterMedianNorm,
    float& outSaturatedPct
) {
    outCenterMedianNorm = 0.0f;
    outSaturatedPct = 0.0f;
    cv::Mat raw16 = loadRaw16(rawPath, width, height);
    if (raw16.empty()) return false;

    float bl[4];
    float effWhite = whiteLevel;
    resolveEffectiveRawLevels(raw16, blackLevel, whiteLevel, bl, effWhite);

    const int cx0 = (width * 3) / 8;
    const int cx1 = (width * 5) / 8;
    const int cy0 = (height * 3) / 8;
    const int cy1 = (height * 5) / 8;
    const float satThresh = effWhite * 0.985f;

    std::vector<float> centerSamples;
    centerSamples.reserve(static_cast<size_t>((cy1 - cy0) / 2 + 1) * ((cx1 - cx0) / 2 + 1));

    size_t totalChecked = 0;
    size_t satCount = 0;
    for (int y = 0; y < height; y += 4) {
        const uint16_t* row = raw16.ptr<uint16_t>(y);
        for (int x = 0; x < width; x += 4) {
            ++totalChecked;
            if (static_cast<float>(row[x]) >= satThresh) ++satCount;
        }
    }
    outSaturatedPct = (totalChecked > 0) ? (100.0f * static_cast<float>(satCount) / static_cast<float>(totalChecked)) : 0.0f;

    for (int y = cy0; y < cy1; y += 2) {
        const uint16_t* row = raw16.ptr<uint16_t>(y);
        const int yPar = y & 1;
        for (int x = cx0; x < cx1; x += 2) {
            const int phase = (yPar << 1) | (x & 1);
            const float span = std::max(1.0f, effWhite - bl[phase]);
            const float norm = (static_cast<float>(row[x]) - bl[phase]) / span;
            centerSamples.push_back(std::clamp(norm, 0.0f, 1.5f));
        }
    }
    outCenterMedianNorm = computeQuantileInPlace(centerSamples, 0.50f);
    return true;
}

bool buildMasterFlatGain16(
    const std::vector<std::string>& flatPaths,
    int width,
    int height,
    const std::vector<std::array<float, 4>>& frameBlackLevels,
    const std::vector<float>& frameWhiteLevels,
    const std::string& outPath,
    FlatBuildMetrics& outMetrics,
    std::string& errorMessage
) {
    outMetrics = FlatBuildMetrics{};
    const int n = static_cast<int>(flatPaths.size());
    if (n <= 0 || width <= 0 || height <= 0) {
        errorMessage = "Nenhum flat válido";
        return false;
    }

    // Pass 1: Measure per-frame, per-Bayer-phase central 20%x20% median signal and effective levels.
    // Normalizing each frame by its own central phase medians eliminates screen flicker / twilight drift
    // AND guarantees zero white-balance tint regardless of light source spectrum!
    std::vector<std::array<float, 4>> effBlack(n, {0.0f, 0.0f, 0.0f, 0.0f});
    std::vector<float> effWhite(n, 1023.0f);
    std::vector<std::array<float, 4>> centerPhaseMed(n, {1.0f, 1.0f, 1.0f, 1.0f});

    const int cx0 = (width * 2) / 5;
    const int cx1 = (width * 3) / 5;
    const int cy0 = (height * 2) / 5;
    const int cy1 = (height * 3) / 5;

    double sumCenterNorm = 0.0;
    double sumSatPct = 0.0;

    for (int i = 0; i < n; ++i) {
        if (isStackCancelled()) {
            errorMessage = "Cancelado";
            return false;
        }
        cv::Mat raw16 = loadRaw16(flatPaths[i], width, height);
        if (raw16.empty()) {
            errorMessage = "Falha ao ler flat " + flatPaths[i];
            return false;
        }

        const float inBl[4] = {
            (static_cast<size_t>(i) < frameBlackLevels.size()) ? frameBlackLevels[i][0] : 0.0f,
            (static_cast<size_t>(i) < frameBlackLevels.size()) ? frameBlackLevels[i][1] : 0.0f,
            (static_cast<size_t>(i) < frameBlackLevels.size()) ? frameBlackLevels[i][2] : 0.0f,
            (static_cast<size_t>(i) < frameBlackLevels.size()) ? frameBlackLevels[i][3] : 0.0f
        };
        const float inWl = (static_cast<size_t>(i) < frameWhiteLevels.size()) ? frameWhiteLevels[i] : 1023.0f;
        resolveEffectiveRawLevels(raw16, inBl, inWl, effBlack[i].data(), effWhite[i]);

        const float satThresh = effWhite[i] * 0.985f;
        size_t totalChecked = 0;
        size_t satCount = 0;
        for (int y = 0; y < height; y += 4) {
            const uint16_t* row = raw16.ptr<uint16_t>(y);
            for (int x = 0; x < width; x += 4) {
                ++totalChecked;
                if (static_cast<float>(row[x]) >= satThresh) ++satCount;
            }
        }
        const float satPct = (totalChecked > 0)
            ? (100.0f * static_cast<float>(satCount) / static_cast<float>(totalChecked))
            : 0.0f;
        sumSatPct += satPct;

        std::vector<float> phaseSamples[4];
        const size_t estPerPhase = static_cast<size_t>((cy1 - cy0) / 2 + 2) * ((cx1 - cx0) / 2 + 2);
        for (int p = 0; p < 4; ++p) phaseSamples[p].reserve(estPerPhase);

        for (int y = cy0; y < cy1; ++y) {
            const uint16_t* row = raw16.ptr<uint16_t>(y);
            const int yPar = y & 1;
            const float blE = effBlack[i][yPar * 2];
            const float blO = effBlack[i][yPar * 2 + 1];
            const int pE = yPar * 2;
            const int pO = yPar * 2 + 1;
            int x = cx0;
            if ((x & 1) != 0) {
                phaseSamples[pO].push_back(std::max(0.0f, static_cast<float>(row[x]) - blO));
                ++x;
            }
            for (; x + 1 < cx1; x += 2) {
                phaseSamples[pE].push_back(std::max(0.0f, static_cast<float>(row[x]) - blE));
                phaseSamples[pO].push_back(std::max(0.0f, static_cast<float>(row[x + 1]) - blO));
            }
            if (x < cx1) {
                phaseSamples[pE].push_back(std::max(0.0f, static_cast<float>(row[x]) - blE));
            }
        }

        float frameNormMean = 0.0f;
        for (int p = 0; p < 4; ++p) {
            const float med = computeQuantileInPlace(phaseSamples[p], 0.50f);
            const float span = std::max(1.0f, effWhite[i] - effBlack[i][p]);
            if (med < span * 0.03f) {
                errorMessage = "Flat muito escuro (< 3% do sinal) — aponte para uma fonte branca uniforme mais clara.";
                return false;
            }
            centerPhaseMed[i][p] = med;
            frameNormMean += (med / span) * 0.25f;
        }
        sumCenterNorm += frameNormMean;
    }

    outMetrics.centerMedianNorm = static_cast<float>(sumCenterNorm / static_cast<double>(n));
    outMetrics.saturatedPct = static_cast<float>(sumSatPct / static_cast<double>(n));
    if (outMetrics.saturatedPct > 18.0f) {
        errorMessage = "Flat muito saturado (> 18% estourado) — reduza o brilho da tela ou use um difusor branco.";
        return false;
    }

    // Pass 2: Strip-streamed per-pixel median of normalized transmission across all N flats
    std::vector<FILE*> streams(n, nullptr);
    auto closeAll = [&]() {
        for (FILE*& fp : streams) {
            if (fp) std::fclose(fp);
            fp = nullptr;
        }
    };
    for (int i = 0; i < n; ++i) {
        streams[i] = std::fopen(flatPaths[i].c_str(), "rb");
        if (!streams[i]) {
            closeAll();
            errorMessage = "Não foi possível abrir " + flatPaths[i];
            return false;
        }
    }

    // Store normalized transmission temporarily in float32 (12MP = 48MB) or build directly into gain16
    // Using CV_16UC1 gain16 directly (24MB for 12MP) allows a single-pass hot/dead-pixel cleanup!
    cv::Mat gainMap(height, width, CV_16UC1);
    const int64_t bytesPerRowAll = static_cast<int64_t>(n) * width * 2LL;
    const int stripRows = std::clamp(
        static_cast<int>((48LL * 1024 * 1024) / std::max<int64_t>(1, bytesPerRowAll)),
        2,
        256
    );
    std::vector<std::vector<uint16_t>> strips(n);
    bool ok = true;

    constexpr float kMinTransmission = 0.20f; // max gain = 5.0x
    constexpr float kMaxTransmission = 2.00f; // min gain = 0.5x

    for (int y0 = 0; y0 < height && ok; y0 += stripRows) {
        if (isStackCancelled()) {
            errorMessage = "Cancelado";
            ok = false;
            break;
        }
        const int rows = std::min(stripRows, height - y0);
        const size_t px = static_cast<size_t>(rows) * width;
        for (int i = 0; i < n; ++i) {
            strips[i].resize(px);
            if (std::fread(strips[i].data(), sizeof(uint16_t), px, streams[i]) != px) {
                errorMessage = "Leitura incompleta do flat " + flatPaths[i];
                ok = false;
                break;
            }
        }
        if (!ok) break;

        cv::parallel_for_(cv::Range(0, rows), [&](const cv::Range& range) {
            std::vector<float> vals(n);
            for (int r = range.start; r < range.end; ++r) {
                const int y = y0 + r;
                const int yPar = y & 1;
                const size_t base = static_cast<size_t>(r) * width;
                uint16_t* dstRow = gainMap.ptr<uint16_t>(y);

                for (int x = 0; x < width; ++x) {
                    const size_t idx = base + x;
                    const int phase = (yPar << 1) | (x & 1);
                    for (int i = 0; i < n; ++i) {
                        const float sig = std::max(0.0f, static_cast<float>(strips[i][idx]) - effBlack[i][phase]);
                        vals[i] = sig / centerPhaseMed[i][phase];
                    }
                    const int mid = n / 2;
                    std::nth_element(vals.begin(), vals.begin() + mid, vals.end());
                    float medT = vals[mid];
                    if ((n & 1) == 0 && n >= 2) {
                        const float lower = *std::max_element(vals.begin(), vals.begin() + mid);
                        medT = 0.5f * (medT + lower);
                    }
                    const float clampedT = std::clamp(medT, kMinTransmission, kMaxTransmission);
                    const float gain = 1.0f / clampedT;
                    dstRow[x] = static_cast<uint16_t>(
                        std::clamp(gain * kFlatGainScaleU16 + 0.5f, 1.0f, 65535.0f)
                    );
                }
            }
        });
    }
    closeAll();
    if (!ok) return false;

    // Suppress isolated single-pixel dead/hot spikes in the flat gain map (same-color 4-neighbor check)
    // so defective sensor photodiodes never create bright pinholes in calibrated light frames.
    for (int y = 2; y < height - 2; ++y) {
        const uint16_t* rM2 = gainMap.ptr<uint16_t>(y - 2);
        uint16_t* r0        = gainMap.ptr<uint16_t>(y);
        const uint16_t* rP2 = gainMap.ptr<uint16_t>(y + 2);
        for (int x = 2; x < width - 2; ++x) {
            const int v = r0[x];
            const int n0 = rM2[x];
            const int n1 = rP2[x];
            const int n2 = r0[x - 2];
            const int n3 = r0[x + 2];
            const int nMax = std::max(std::max(n0, n1), std::max(n2, n3));
            const int nMin = std::min(std::min(n0, n1), std::min(n2, n3));
            const int nMed = (n0 + n1 + n2 + n3 - nMax - nMin) / 2;
            const int tol = std::max((nMax - nMin) * 2, static_cast<int>(0.15f * kFlatGainScaleU16));
            if (std::abs(v - nMed) > tol) {
                r0[x] = static_cast<uint16_t>(nMed);
            }
        }
    }

    // Measure diagnostic vignetting metrics (corner-to-center transmission & max gain)
    const int cw = std::max(8, width / 10);
    const int ch = std::max(8, height / 10);
    const int cornerBoxes[4][4] = {
        {0, 0, cw, ch},
        {width - cw, 0, width, ch},
        {0, height - ch, cw, height},
        {width - cw, height - ch, width, height}
    };
    double cornerTransSum = 0.0;
    size_t cornerTransCount = 0;
    float maxGainFound = 1.0f;
    for (const auto& box : cornerBoxes) {
        for (int y = box[1]; y < box[3]; y += 2) {
            const uint16_t* row = gainMap.ptr<uint16_t>(y);
            for (int x = box[0]; x < box[2]; x += 2) {
                const float g = static_cast<float>(row[x]) / kFlatGainScaleU16;
                if (g > maxGainFound) maxGainFound = g;
                cornerTransSum += (1.0 / std::max(0.2, static_cast<double>(g)));
                ++cornerTransCount;
            }
        }
    }
    outMetrics.cornerToCenterRatio = (cornerTransCount > 0)
        ? static_cast<float>(cornerTransSum / static_cast<double>(cornerTransCount))
        : 1.0f;
    outMetrics.maxGain = maxGainFound;

    // Write packed CV_16UC1 gain map to disk
    FILE* out = std::fopen(outPath.c_str(), "wb");
    if (!out) {
        errorMessage = "Não foi possível criar " + outPath;
        return false;
    }
    const size_t totalPx = static_cast<size_t>(width) * static_cast<size_t>(height);
    const cv::Mat cont = gainMap.isContinuous() ? gainMap : gainMap.clone();
    const size_t written = std::fwrite(cont.data, sizeof(uint16_t), totalPx, out);
    const int closeRes = std::fclose(out);
    if (written != totalPx || closeRes != 0) {
        std::remove(outPath.c_str());
        errorMessage = "Falha ao gravar Master Flat (disco cheio?)";
        return false;
    }

    LOGI("Built Master Flat (%dx%d from %d frames): centerNorm=%.1f%%, corner/center=%.1f%%, maxGain=%.2fx, sat=%.2f%%",
         width, height, n,
         outMetrics.centerMedianNorm * 100.0f,
         outMetrics.cornerToCenterRatio * 100.0f,
         outMetrics.maxGain,
         outMetrics.saturatedPct);
    return true;
}

bool saveRaw16Buffer(
    const uint8_t* data,
    int dataSizeBytes,
    int width,
    int height,
    int rowStrideBytes,
    const std::string& outPath
) {
    if (!data || width <= 0 || height <= 0) {
        LOGE("Invalid RAW dimensions or null buffer");
        return false;
    }

    const int packedRowBytes = width * 2;
    const int effectiveStride = (rowStrideBytes >= packedRowBytes) ? rowStrideBytes : packedRowBytes;
    const size_t minRequired = static_cast<size_t>(effectiveStride) * static_cast<size_t>(height - 1) + packedRowBytes;
    if (static_cast<size_t>(dataSizeBytes) < minRequired) {
        LOGE("Buffer too small: got %d, expected at least %zu", dataSizeBytes, minRequired);
        return false;
    }

    FILE* fp = std::fopen(outPath.c_str(), "wb");
    if (!fp) {
        LOGE("Failed to open output RAW path: %s", outPath.c_str());
        return false;
    }

    bool ok = true;
    if (effectiveStride == packedRowBytes) {
        const size_t totalBytes = static_cast<size_t>(packedRowBytes) * static_cast<size_t>(height);
        if (std::fwrite(data, 1, totalBytes, fp) != totalBytes) {
            ok = false;
        }
    } else {
        for (int y = 0; y < height; ++y) {
            const uint8_t* rowPtr = data + static_cast<size_t>(y) * static_cast<size_t>(effectiveStride);
            if (std::fwrite(rowPtr, 1, packedRowBytes, fp) != static_cast<size_t>(packedRowBytes)) {
                ok = false;
                break;
            }
        }
    }

    if (std::fclose(fp) != 0) {
        ok = false;
    }
    if (!ok) {
        std::remove(outPath.c_str());
    }
    return ok;
}

cv::Mat loadAndDemosaicRaw16(
    const std::string& rawPath,
    int width,
    int height,
    int cfaPattern,
    const float blackLevel[4],
    float whiteLevel,
    const LensShadingGrid& shading,
    const MasterDark* masterDark,
    const MasterFlat* masterFlat
) {
    if (width <= 0 || height <= 0 || isStackCancelled()) {
        return {};
    }

    FILE* fp = std::fopen(rawPath.c_str(), "rb");
    if (!fp) {
        LOGE("Cannot open RAW file: %s", rawPath.c_str());
        return {};
    }

    cv::Mat raw16(height, width, CV_16UC1);
    const size_t expectedBytes = static_cast<size_t>(width) * static_cast<size_t>(height) * sizeof(uint16_t);
    const size_t readBytes = std::fread(raw16.data, 1, expectedBytes, fp);
    std::fclose(fp);

    if (readBytes != expectedBytes) {
        LOGE("Short read on %s: %zu / %zu", rawPath.c_str(), readBytes, expectedBytes);
        return {};
    }

    // Sanity-check actual RAW bit depth vs metadata whiteLevel to protect against HALs
    // reporting 10-bit whiteLevel (1023) while outputting 12/14/16-bit packed samples.
    uint16_t sampledMax = 0;
    uint16_t sampledMin = 65535;
    for (int y = 0; y < height; y += 4) {
        const uint16_t* row = raw16.ptr<uint16_t>(y);
        for (int x = 0; x < width; x += 4) {
            const uint16_t v = row[x];
            if (v > sampledMax) sampledMax = v;
            if (v < sampledMin) sampledMin = v;
        }
    }

    float effectiveWhite = std::max(255.0f, whiteLevel);
    float bl[4] = {blackLevel[0], blackLevel[1], blackLevel[2], blackLevel[3]};

    if (static_cast<float>(sampledMax) > effectiveWhite * 1.15f) {
        const float prevWhite = effectiveWhite;
        if (sampledMax <= 4095) {
            effectiveWhite = 4095.0f;
        } else if (sampledMax <= 16383) {
            effectiveWhite = 16383.0f;
        } else {
            effectiveWhite = 65535.0f;
        }
        const float ratio = (effectiveWhite + 1.0f) / (prevWhite + 1.0f);
        // Scale black level only if the actual dark floor also shifted upward proportionally
        const float maxBl = std::max(std::max(bl[0], bl[1]), std::max(bl[2], bl[3]));
        if (maxBl > 0.0f && static_cast<float>(sampledMin) >= maxBl * ratio * 0.65f) {
            for (int c = 0; c < 4; ++c) bl[c] *= ratio;
        }
        LOGW("RAW bit-depth mismatch: sampledMax=%u > whiteLevel=%.0f; auto-upgraded whiteLevel to %.0f",
             static_cast<unsigned>(sampledMax), prevWhite, effectiveWhite);
    }

    // Black-level subtraction + Dark subtraction + Master Flat (or fallback Lens Shading) + pedestal scale.
    // Signal range [0, 1] maps to [kRawPedestalU16, 65535], keeping negative read noise unclipped.
    const float usableRangeU16 = 65535.0f - kRawPedestalU16;
    const bool useFlat = (masterFlat != nullptr && masterFlat->valid(width, height));
    // Never double-correct vignetting: empirical Master Flat supersedes HAL LensShadingMap!
    const bool useShading = !useFlat && shading.valid();
    const bool useDark = (masterDark != nullptr && masterDark->valid(width, height));
    const float gxScale = useShading ? (static_cast<float>(shading.cols - 1) / std::max(1, width - 1)) : 0.0f;
    const float gyScale = useShading ? (static_cast<float>(shading.rows - 1) / std::max(1, height - 1)) : 0.0f;
    constexpr float invFlatScale = 1.0f / kFlatGainScaleU16;

    // Dark current subtraction (dark - darkBlack) BEFORE flat-fielding, hot-pixel filtering, and demosaicing
    float dBl[4] = {0.0f, 0.0f, 0.0f, 0.0f};
    if (useDark) {
        for (int c = 0; c < 4; ++c) dBl[c] = masterDark->black[c];
    }

    cv::parallel_for_(cv::Range(0, height), [&](const cv::Range& range) {
        for (int y = range.start; y < range.end; ++y) {
            uint16_t* row = raw16.ptr<uint16_t>(y);
            const uint16_t* darkRow = useDark ? masterDark->raw16.ptr<uint16_t>(y) : nullptr;
            const uint16_t* flatRow = useFlat ? masterFlat->gain16.ptr<uint16_t>(y) : nullptr;
            const int yPar = y & 1;
            const float blEven = (yPar == 0) ? bl[0] : bl[2];
            const float blOdd  = (yPar == 0) ? bl[1] : bl[3];
            const float dBlEven = (yPar == 0) ? dBl[0] : dBl[2];
            const float dBlOdd  = (yPar == 0) ? dBl[1] : dBl[3];
            const float invSpanEven = usableRangeU16 / std::max(1.0f, effectiveWhite - blEven);
            const float invSpanOdd  = usableRangeU16 / std::max(1.0f, effectiveWhite - blOdd);

            if (useFlat) {
                int x = 0;
                for (; x + 1 < width; x += 2) {
                    const float g0 = static_cast<float>(flatRow[x]) * invFlatScale;
                    const float g1 = static_cast<float>(flatRow[x + 1]) * invFlatScale;
                    float s0 = static_cast<float>(row[x]) - blEven;
                    float s1 = static_cast<float>(row[x + 1]) - blOdd;
                    if (darkRow) {
                        s0 -= (static_cast<float>(darkRow[x]) - dBlEven);
                        s1 -= (static_cast<float>(darkRow[x + 1]) - dBlOdd);
                    }
                    const float v0 = s0 * invSpanEven * g0 + kRawPedestalU16;
                    const float v1 = s1 * invSpanOdd * g1 + kRawPedestalU16;
                    row[x]     = static_cast<uint16_t>(std::clamp(v0 + 0.5f, 0.0f, 65535.0f));
                    row[x + 1] = static_cast<uint16_t>(std::clamp(v1 + 0.5f, 0.0f, 65535.0f));
                }
                if (x < width) {
                    const float g0 = static_cast<float>(flatRow[x]) * invFlatScale;
                    float s0 = static_cast<float>(row[x]) - blEven;
                    if (darkRow) {
                        s0 -= (static_cast<float>(darkRow[x]) - dBlEven);
                    }
                    const float v0 = s0 * invSpanEven * g0 + kRawPedestalU16;
                    row[x] = static_cast<uint16_t>(std::clamp(v0 + 0.5f, 0.0f, 65535.0f));
                }
            } else if (!useShading) {
                int x = 0;
                for (; x + 1 < width; x += 2) {
                    float s0 = static_cast<float>(row[x]) - blEven;
                    float s1 = static_cast<float>(row[x + 1]) - blOdd;
                    if (darkRow) {
                        s0 -= (static_cast<float>(darkRow[x]) - dBlEven);
                        s1 -= (static_cast<float>(darkRow[x + 1]) - dBlOdd);
                    }
                    const float v0 = s0 * invSpanEven + kRawPedestalU16;
                    const float v1 = s1 * invSpanOdd + kRawPedestalU16;
                    row[x]     = static_cast<uint16_t>(std::clamp(v0 + 0.5f, 0.0f, 65535.0f));
                    row[x + 1] = static_cast<uint16_t>(std::clamp(v1 + 0.5f, 0.0f, 65535.0f));
                }
                if (x < width) {
                    float s0 = static_cast<float>(row[x]) - blEven;
                    if (darkRow) {
                        s0 -= (static_cast<float>(darkRow[x]) - dBlEven);
                    }
                    const float v0 = s0 * invSpanEven + kRawPedestalU16;
                    row[x] = static_cast<uint16_t>(std::clamp(v0 + 0.5f, 0.0f, 65535.0f));
                }
            } else {
                const float gy = static_cast<float>(y) * gyScale;
                const int chEven = shadingChannelIndex(cfaPattern, yPar, 0);
                const int chOdd  = shadingChannelIndex(cfaPattern, yPar, 1);

                int x = 0;
                for (; x + 1 < width; x += 2) {
                    const float g0 = sampleShadingGain(shading, static_cast<float>(x) * gxScale, gy, chEven);
                    const float g1 = sampleShadingGain(shading, static_cast<float>(x + 1) * gxScale, gy, chOdd);
                    float s0 = static_cast<float>(row[x]) - blEven;
                    float s1 = static_cast<float>(row[x + 1]) - blOdd;
                    if (darkRow) {
                        s0 -= (static_cast<float>(darkRow[x]) - dBlEven);
                        s1 -= (static_cast<float>(darkRow[x + 1]) - dBlOdd);
                    }
                    const float v0 = s0 * invSpanEven * g0 + kRawPedestalU16;
                    const float v1 = s1 * invSpanOdd * g1 + kRawPedestalU16;
                    row[x]     = static_cast<uint16_t>(std::clamp(v0 + 0.5f, 0.0f, 65535.0f));
                    row[x + 1] = static_cast<uint16_t>(std::clamp(v1 + 0.5f, 0.0f, 65535.0f));
                }
                if (x < width) {
                    const float g0 = sampleShadingGain(shading, static_cast<float>(x) * gxScale, gy, chEven);
                    float s0 = static_cast<float>(row[x]) - blEven;
                    if (darkRow) {
                        s0 -= (static_cast<float>(darkRow[x]) - dBlEven);
                    }
                    const float v0 = s0 * invSpanEven * g0 + kRawPedestalU16;
                    row[x] = static_cast<uint16_t>(std::clamp(v0 + 0.5f, 0.0f, 65535.0f));
                }
            }
        }
    });

    if (isStackCancelled()) {
        return {};
    }

    // Remove isolated hot/dead pixels before Bayer demosaicing so they never turn into 3x3 fake stars
    removeBayerHotPixels(raw16);

    // Edge-Aware Bayer demosaicing (verified for OpenCV 4.10 on CV_16UC1):
    //   0: RGGB -> COLOR_BayerBG2BGR_EA
    //   1: GRBG -> COLOR_BayerGB2BGR_EA
    //   2: GBRG -> COLOR_BayerGR2BGR_EA
    //   3: BGGR -> COLOR_BayerRG2BGR_EA
    cv::Mat bgr16;
    if (cfaPattern == 5) {
        // Safety fallback for monochrome sensor buffers
        cv::cvtColor(raw16, bgr16, cv::COLOR_GRAY2BGR);
    } else {
        int bayerCode = cv::COLOR_BayerBG2BGR_EA;
        switch (cfaPattern) {
            case 0: bayerCode = cv::COLOR_BayerBG2BGR_EA; break;
            case 1: bayerCode = cv::COLOR_BayerGB2BGR_EA; break;
            case 2: bayerCode = cv::COLOR_BayerGR2BGR_EA; break;
            case 3: bayerCode = cv::COLOR_BayerRG2BGR_EA; break;
            default: bayerCode = cv::COLOR_BayerBG2BGR_EA; break;
        }
        cv::cvtColor(raw16, bgr16, bayerCode);
    }
    raw16.release();

    cv::Mat linearBgr32f;
    bgr16.convertTo(linearBgr32f, CV_32FC3, 1.0 / 65535.0);
    return linearBgr32f;
}

void finalizeLinearColorSpace(
    cv::Mat& bgr32f,
    const cv::Mat& validMask,
    const float wbGainsRgb[3],
    const float colorMatrixRgb[9]
) {
    if (bgr32f.empty()) return;

    const float wbR = std::clamp(wbGainsRgb[0], 0.5f, 5.0f);
    const float wbG = std::clamp(wbGainsRgb[1], 0.5f, 5.0f);
    const float wbB = std::clamp(wbGainsRgb[2], 0.5f, 5.0f);

    const float m00 = colorMatrixRgb[0], m01 = colorMatrixRgb[1], m02 = colorMatrixRgb[2];
    const float m10 = colorMatrixRgb[3], m11 = colorMatrixRgb[4], m12 = colorMatrixRgb[5];
    const float m20 = colorMatrixRgb[6], m21 = colorMatrixRgb[7], m22 = colorMatrixRgb[8];

    const float invRange = 1.0f / (1.0f - kRawPedestal);
    const bool hasMask = !validMask.empty() && validMask.rows == bgr32f.rows && validMask.cols == bgr32f.cols;

    for (int y = 0; y < bgr32f.rows; ++y) {
        cv::Vec3f* row = bgr32f.ptr<cv::Vec3f>(y);
        const uint8_t* mRow = hasMask ? validMask.ptr<uint8_t>(y) : nullptr;

        for (int x = 0; x < bgr32f.cols; ++x) {
            if (mRow && mRow[x] == 0) {
                row[x] = cv::Vec3f(0.0f, 0.0f, 0.0f);
                continue;
            }

            // 1. Subtract negative-noise pedestal and rescale to [0, 1] camera linear light
            const float camB = std::max(0.0f, (row[x][0] - kRawPedestal) * invRange);
            const float camG = std::max(0.0f, (row[x][1] - kRawPedestal) * invRange);
            const float camR = std::max(0.0f, (row[x][2] - kRawPedestal) * invRange);

            const float maxSensorC = std::max(camR, std::max(camG, camB));
            if (maxSensorC >= 0.985f) {
                // True sensor full-well saturation (e.g. bright star core): roll cleanly to neutral white
                // instead of magenta/colored clipping artifacts.
                const float rWb = std::min(camR * wbR, 1.0f);
                const float gWb = std::min(camG * wbG, 1.0f);
                const float bWb = std::min(camB * wbB, 1.0f);
                float linR = m00 * rWb + m01 * gWb + m02 * bWb;
                float linG = m10 * rWb + m11 * gWb + m12 * bWb;
                float linB = m20 * rWb + m21 * gWb + m22 * bWb;
                const float tSat = std::clamp((maxSensorC - 0.985f) / 0.015f, 0.0f, 1.0f);
                linR = linR * (1.0f - tSat) + tSat;
                linG = linG * (1.0f - tSat) + tSat;
                linB = linB * (1.0f - tSat) + tSat;
                row[x][0] = std::clamp(linB, 0.0f, 1.0f);
                row[x][1] = std::clamp(linG, 0.0f, 1.0f);
                row[x][2] = std::clamp(linR, 0.0f, 1.0f);
                continue;
            }

            // 2. Unsaturated linear light: preserve exact chromaticity through WB + 3x3 DNG matrix,
            //    then hue-preserving soft highlight normalization if any sRGB channel exceeds 1.0.
            const float rWb = camR * wbR;
            const float gWb = camG * wbG;
            const float bWb = camB * wbB;

            float linR = std::max(0.0f, m00 * rWb + m01 * gWb + m02 * bWb);
            float linG = std::max(0.0f, m10 * rWb + m11 * gWb + m12 * bWb);
            float linB = std::max(0.0f, m20 * rWb + m21 * gWb + m22 * bWb);

            const float maxLin = std::max(linR, std::max(linG, linB));
            if (maxLin > 1.0f) {
                const float invMax = 1.0f / maxLin;
                linR *= invMax;
                linG *= invMax;
                linB *= invMax;
            }

            row[x][0] = std::clamp(linB, 0.0f, 1.0f);
            row[x][1] = std::clamp(linG, 0.0f, 1.0f);
            row[x][2] = std::clamp(linR, 0.0f, 1.0f);
        }
    }
}

} // namespace astro
