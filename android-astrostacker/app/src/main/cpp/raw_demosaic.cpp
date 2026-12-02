#include "raw_demosaic.hpp"

#include <algorithm>
#include <cstdio>
#include <vector>
#include <android/log.h>
#include <opencv2/imgproc.hpp>

#define LOG_TAG "AstroRawDemosaic"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace astro {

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

    std::fclose(fp);
    return ok;
}

cv::Mat loadAndDemosaicRaw16(
    const std::string& rawPath,
    int width,
    int height,
    int cfaPattern,
    const float blackLevel[4],
    float whiteLevel
) {
    if (width <= 0 || height <= 0) {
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

    // Black-level subtraction & scaling to full 16-bit range before Bayer demosaicing.
    const float bl00 = blackLevel[0];
    const float bl01 = blackLevel[1];
    const float bl10 = blackLevel[2];
    const float bl11 = blackLevel[3];
    const float denomBase = std::max(1.0f, whiteLevel);

    for (int y = 0; y < height; ++y) {
        uint16_t* row = raw16.ptr<uint16_t>(y);
        const float blEvenCol = ((y & 1) == 0) ? bl00 : bl10;
        const float blOddCol = ((y & 1) == 0) ? bl01 : bl11;
        const float scaleEven = 65535.0f / std::max(1.0f, denomBase - blEvenCol);
        const float scaleOdd = 65535.0f / std::max(1.0f, denomBase - blOddCol);

        int x = 0;
        for (; x + 1 < width; x += 2) {
            const float v0 = (static_cast<float>(row[x]) - blEvenCol) * scaleEven;
            const float v1 = (static_cast<float>(row[x + 1]) - blOddCol) * scaleOdd;
            row[x] = static_cast<uint16_t>(std::clamp(v0, 0.0f, 65535.0f));
            row[x + 1] = static_cast<uint16_t>(std::clamp(v1, 0.0f, 65535.0f));
        }
        if (x < width) {
            const float v0 = (static_cast<float>(row[x]) - blEvenCol) * scaleEven;
            row[x] = static_cast<uint16_t>(std::clamp(v0, 0.0f, 65535.0f));
        }
    }

    // Android CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT mapping:
    // 0: RGGB -> OpenCV COLOR_BayerBG2BGR
    // 1: GRBG -> OpenCV COLOR_BayerGB2BGR
    // 2: GBRG -> OpenCV COLOR_BayerGR2BGR
    // 3: BGGR -> OpenCV COLOR_BayerRG2BGR
    int bayerCode = cv::COLOR_BayerBG2BGR;
    switch (cfaPattern) {
        case 0: bayerCode = cv::COLOR_BayerBG2BGR; break;
        case 1: bayerCode = cv::COLOR_BayerGB2BGR; break;
        case 2: bayerCode = cv::COLOR_BayerGR2BGR; break;
        case 3: bayerCode = cv::COLOR_BayerRG2BGR; break;
        default: bayerCode = cv::COLOR_BayerBG2BGR; break;
    }

    cv::Mat bgr16;
    cv::cvtColor(raw16, bgr16, bayerCode);
    raw16.release();

    cv::Mat linearBgr32f;
    bgr16.convertTo(linearBgr32f, CV_32FC3, 1.0 / 65535.0);
    return linearBgr32f;
}

} // namespace astro
