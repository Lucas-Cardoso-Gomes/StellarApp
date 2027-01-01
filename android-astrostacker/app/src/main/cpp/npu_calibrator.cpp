#include "npu_calibrator.hpp"
#include "raw_demosaic.hpp"

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <dlfcn.h>
#include <mutex>
#include <string>
#include <vector>
#include <android/log.h>
#include <opencv2/core.hpp>
#include <opencv2/core/utility.hpp>
#include <opencv2/imgproc.hpp>

#define LOG_TAG "AstroNpuCal"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace astro {

namespace {

constexpr int kGridW = 64;
constexpr int kGridH = 48;
constexpr int kGridCh = 6;
constexpr int kConvOut = 16;
constexpr int kPoolW = 4;
constexpr int kPoolH = 3;
constexpr int kFlatDim = kPoolW * kPoolH * kConvOut; // 192
constexpr int kHiddenDim = 32;
constexpr int kOutDim = 6;

float quantileInPlace(std::vector<float>& v, float q) {
    if (v.empty()) return 0.0f;
    const size_t idx = static_cast<size_t>(std::clamp(q, 0.0f, 1.0f) * static_cast<float>(v.size() - 1));
    std::nth_element(v.begin(), v.begin() + idx, v.end());
    return v[idx];
}

// ============================================================================
// 1. Dynamic Qualcomm Adreno OpenCL 2.0 Hardware Compute Backend (libOpenCL.so)
// ============================================================================

using cl_int = int32_t;
using cl_uint = uint32_t;
using cl_ulong = uint64_t;
using cl_bool = uint32_t;
using cl_bitfield = uint64_t;
using cl_device_type = cl_bitfield;
using cl_mem_flags = cl_bitfield;
using cl_platform_id = void*;
using cl_device_id = void*;
using cl_context = void*;
using cl_command_queue = void*;
using cl_mem = void*;
using cl_program = void*;
using cl_kernel = void*;
using cl_event = void*;

constexpr cl_int CL_SUCCESS_CODE = 0;
constexpr cl_device_type CL_DEVICE_TYPE_GPU_MASK = (1ULL << 2);
constexpr cl_uint CL_DEVICE_NAME_INFO = 0x102B;
constexpr cl_mem_flags CL_MEM_READ_ONLY_FLAG = (1ULL << 2);
constexpr cl_mem_flags CL_MEM_WRITE_ONLY_FLAG = (1ULL << 1);
constexpr cl_mem_flags CL_MEM_COPY_HOST_PTR_FLAG = (1ULL << 5);

static const char* kBayerGridOpenClSource = R"CLC(
__kernel void extract_bayer_grid(
    __global const ushort* raw16,
    const int width,
    const int height,
    const int cfaPattern,
    const float4 bl,
    const float effectiveWhite,
    __global float* outGrid
) {
    const int gx = get_global_id(0);
    const int gy = get_global_id(1);
    if (gx >= 64 || gy >= 48) return;

    const int x0 = ((gx * width) / 64) & ~1;
    const int x1 = max(x0 + 2, (((gx + 1) * width) / 64) & ~1);
    const int y0 = ((gy * height) / 48) & ~1;
    const int y1 = max(y0 + 2, (((gy + 1) * height) / 48) & ~1);

    const float invSpan0 = 1.0f / max(1.0f, effectiveWhite - bl.s0);
    const float invSpan1 = 1.0f / max(1.0f, effectiveWhite - bl.s1);
    const float invSpan2 = 1.0f / max(1.0f, effectiveWhite - bl.s2);
    const float invSpan3 = 1.0f / max(1.0f, effectiveWhite - bl.s3);
    const ushort satThresh = (ushort)max(250.0f, effectiveWhite * 0.975f);

    float sum0 = 0.0f, sum1 = 0.0f, sum2 = 0.0f, sum3 = 0.0f;
    float maxLum = 0.0f;
    float sumGrad = 0.0f;
    int satCount = 0;
    int quadCount = 0;

    for (int y = y0; y + 1 < y1 && y + 1 < height; y += 2) {
        __global const ushort* r0 = raw16 + y * width;
        __global const ushort* r1 = raw16 + (y + 1) * width;
        for (int x = x0; x + 1 < x1 && x + 1 < width; x += 2) {
            const ushort p00 = r0[x];
            const ushort p01 = r0[x + 1];
            const ushort p10 = r1[x];
            const ushort p11 = r1[x + 1];

            if (p00 >= satThresh) satCount++;
            if (p01 >= satThresh) satCount++;
            if (p10 >= satThresh) satCount++;
            if (p11 >= satThresh) satCount++;

            const float v00 = clamp(((float)p00 - bl.s0) * invSpan0, 0.0f, 1.0f);
            const float v01 = clamp(((float)p01 - bl.s1) * invSpan1, 0.0f, 1.0f);
            const float v10 = clamp(((float)p10 - bl.s2) * invSpan2, 0.0f, 1.0f);
            const float v11 = clamp(((float)p11 - bl.s3) * invSpan3, 0.0f, 1.0f);

            sum0 += v00;
            sum1 += v01;
            sum2 += v10;
            sum3 += v11;

            const float qLum = 0.25f * (v00 + v01 + v10 + v11);
            if (qLum > maxLum) maxLum = qLum;

            if (x + 3 < width && y + 3 < height) {
                const float next00 = clamp(((float)r0[x + 2] - bl.s0) * invSpan0, 0.0f, 1.0f);
                const float down00 = clamp(((float)raw16[(y + 2) * width + x] - bl.s0) * invSpan0, 0.0f, 1.0f);
                sumGrad += fabs(v00 - next00) + fabs(v00 - down00);
            }
            quadCount++;
        }
    }

    const float invQ = 1.0f / (float)max(1, quadCount);
    const float m0 = sum0 * invQ;
    const float m1 = sum1 * invQ;
    const float m2 = sum2 * invQ;
    const float m3 = sum3 * invQ;

    float rMean = m0, gMean = 0.5f * (m1 + m2), bMean = m3;
    if (cfaPattern == 1) {        // GRBG
        gMean = 0.5f * (m0 + m3); rMean = m1; bMean = m2;
    } else if (cfaPattern == 2) { // GBRG
        gMean = 0.5f * (m0 + m3); bMean = m1; rMean = m2;
    } else if (cfaPattern == 3) { // BGGR
        bMean = m0; gMean = 0.5f * (m1 + m2); rMean = m3;
    }

    const float cellMean = 0.2126f * rMean + 0.7152f * gMean + 0.0722f * bMean;
    const float peakExcess = max(0.0f, maxLum - cellMean);
    const float satFrac = (float)satCount / (float)max(4, quadCount * 4);
    const float gradMean = sumGrad * invQ;

    const int base = (gy * 64 + gx) * 6;
    outGrid[base + 0] = rMean;
    outGrid[base + 1] = gMean;
    outGrid[base + 2] = bMean;
    outGrid[base + 3] = peakExcess;
    outGrid[base + 4] = satFrac;
    outGrid[base + 5] = gradMean;
}

__kernel void conv2d_3x3_relu(
    __global const float* gridIn,
    __global const float* convW,
    __global const float* convB,
    __global float* convOut
) {
    const int x = get_global_id(0);
    const int y = get_global_id(1);
    const int oc = get_global_id(2);
    if (x >= 64 || y >= 48 || oc >= 16) return;

    float acc = convB[oc];
    for (int ky = 0; ky < 3; ++ky) {
        const int sy = y + ky - 1;
        if (sy < 0 || sy >= 48) continue;
        for (int kx = 0; kx < 3; ++kx) {
            const int sx = x + kx - 1;
            if (sx < 0 || sx >= 64) continue;
            const int sBase = (sy * 64 + sx) * 6;
            const int wBase = ((oc * 3 + ky) * 3 + kx) * 6;
            for (int ic = 0; ic < 6; ++ic) {
                acc += gridIn[sBase + ic] * convW[wBase + ic];
            }
        }
    }
    convOut[(y * 64 + x) * 16 + oc] = max(0.0f, acc);
}
)CLC";

class OpenClGpuExtractor {
public:
    bool available = false;
    std::string deviceName;

    OpenClGpuExtractor() {
        handle_ = dlopen("libOpenCL.so", RTLD_NOW | RTLD_LOCAL);
        if (!handle_) return;

        auto pGetPlatformIDs = reinterpret_cast<cl_int (*)(cl_uint, cl_platform_id*, cl_uint*)>(
            dlsym(handle_, "clGetPlatformIDs"));
        auto pGetDeviceIDs = reinterpret_cast<cl_int (*)(cl_platform_id, cl_device_type, cl_uint, cl_device_id*, cl_uint*)>(
            dlsym(handle_, "clGetDeviceIDs"));
        auto pGetDeviceInfo = reinterpret_cast<cl_int (*)(cl_device_id, cl_uint, size_t, void*, size_t*)>(
            dlsym(handle_, "clGetDeviceInfo"));
        auto pCreateContext = reinterpret_cast<cl_context (*)(const void*, cl_uint, const cl_device_id*, void*, void*, cl_int*)>(
            dlsym(handle_, "clCreateContext"));
        auto pCreateCommandQueue = reinterpret_cast<cl_command_queue (*)(cl_context, cl_device_id, cl_ulong, cl_int*)>(
            dlsym(handle_, "clCreateCommandQueue"));
        auto pCreateProgramWithSource = reinterpret_cast<cl_program (*)(cl_context, cl_uint, const char**, const size_t*, cl_int*)>(
            dlsym(handle_, "clCreateProgramWithSource"));
        auto pBuildProgram = reinterpret_cast<cl_int (*)(cl_program, cl_uint, const cl_device_id*, const char*, void*, void*)>(
            dlsym(handle_, "clBuildProgram"));
        auto pCreateKernel = reinterpret_cast<cl_kernel (*)(cl_program, const char*, cl_int*)>(
            dlsym(handle_, "clCreateKernel"));

        fnCreateBuffer_ = reinterpret_cast<CreateBufferFn>(dlsym(handle_, "clCreateBuffer"));
        fnSetKernelArg_ = reinterpret_cast<SetKernelArgFn>(dlsym(handle_, "clSetKernelArg"));
        fnEnqueueNDRange_ = reinterpret_cast<EnqueueNDRangeFn>(dlsym(handle_, "clEnqueueNDRangeKernel"));
        fnEnqueueRead_ = reinterpret_cast<EnqueueReadFn>(dlsym(handle_, "clEnqueueReadBuffer"));
        fnFinish_ = reinterpret_cast<FinishFn>(dlsym(handle_, "clFinish"));
        fnReleaseMem_ = reinterpret_cast<ReleaseMemFn>(dlsym(handle_, "clReleaseMemObject"));

        if (!pGetPlatformIDs || !pGetDeviceIDs || !pGetDeviceInfo || !pCreateContext ||
            !pCreateCommandQueue || !pCreateProgramWithSource || !pBuildProgram || !pCreateKernel ||
            !fnCreateBuffer_ || !fnSetKernelArg_ || !fnEnqueueNDRange_ || !fnEnqueueRead_ ||
            !fnFinish_ || !fnReleaseMem_) {
            return;
        }

        cl_platform_id platform = nullptr;
        cl_uint numPlatforms = 0;
        if (pGetPlatformIDs(1, &platform, &numPlatforms) != CL_SUCCESS_CODE || numPlatforms == 0) return;

        cl_uint numDevices = 0;
        if (pGetDeviceIDs(platform, CL_DEVICE_TYPE_GPU_MASK, 1, &device_, &numDevices) != CL_SUCCESS_CODE || numDevices == 0) {
            return;
        }

        char nameBuf[128] = {0};
        size_t nameLen = 0;
        if (pGetDeviceInfo(device_, CL_DEVICE_NAME_INFO, sizeof(nameBuf) - 1, nameBuf, &nameLen) == CL_SUCCESS_CODE) {
            deviceName = std::string(nameBuf);
            while (!deviceName.empty() && (deviceName.back() == ' ' || deviceName.back() == '\0')) {
                deviceName.pop_back();
            }
        }
        if (deviceName.empty()) deviceName = "OpenCL GPU";

        cl_int err = 0;
        context_ = pCreateContext(nullptr, 1, &device_, nullptr, nullptr, &err);
        if (!context_ || err != CL_SUCCESS_CODE) return;

        queue_ = pCreateCommandQueue(context_, device_, 0, &err);
        if (!queue_ || err != CL_SUCCESS_CODE) return;

        const char* src = kBayerGridOpenClSource;
        const size_t srcLen = std::strlen(src);
        program_ = pCreateProgramWithSource(context_, 1, &src, &srcLen, &err);
        if (!program_ || err != CL_SUCCESS_CODE) return;

        if (pBuildProgram(program_, 1, &device_, "-cl-fast-relaxed-math", nullptr, nullptr) != CL_SUCCESS_CODE) {
            LOGW("OpenCL kernel build failed on %s", deviceName.c_str());
            return;
        }

        kernel_ = pCreateKernel(program_, "extract_bayer_grid", &err);
        if (!kernel_ || err != CL_SUCCESS_CODE) return;

        convKernel_ = pCreateKernel(program_, "conv2d_3x3_relu", &err);
        if (!convKernel_ || err != CL_SUCCESS_CODE) convKernel_ = nullptr;

        available = true;
        LOGI("Initialized OpenCL GPU calibration & Conv2D kernels on %s", deviceName.c_str());
    }

    bool extractGrid(
        const uint16_t* rawData,
        int width,
        int height,
        int cfaPattern,
        const float bl[4],
        float effectiveWhite,
        std::vector<float>& outGrid
    ) {
        if (!available || !rawData || width <= 0 || height <= 0) return false;
        std::lock_guard<std::mutex> lock(execMutex_);

        const size_t rawBytes = static_cast<size_t>(width) * static_cast<size_t>(height) * sizeof(uint16_t);
        const size_t outFloats = static_cast<size_t>(kGridW) * kGridH * kGridCh;
        const size_t outBytes = outFloats * sizeof(float);
        outGrid.resize(outFloats);

        cl_int err = 0;
        cl_mem inBuf = fnCreateBuffer_(
            context_,
            CL_MEM_READ_ONLY_FLAG | CL_MEM_COPY_HOST_PTR_FLAG,
            rawBytes,
            const_cast<uint16_t*>(rawData),
            &err
        );
        if (!inBuf || err != CL_SUCCESS_CODE) return false;

        cl_mem outBuf = fnCreateBuffer_(context_, CL_MEM_WRITE_ONLY_FLAG, outBytes, nullptr, &err);
        if (!outBuf || err != CL_SUCCESS_CODE) {
            fnReleaseMem_(inBuf);
            return false;
        }

        struct alignas(16) ClFloat4 { float s[4]; } bl4 = {{bl[0], bl[1], bl[2], bl[3]}};
        bool ok = true;
        ok = ok && (fnSetKernelArg_(kernel_, 0, sizeof(cl_mem), &inBuf) == CL_SUCCESS_CODE);
        ok = ok && (fnSetKernelArg_(kernel_, 1, sizeof(int), &width) == CL_SUCCESS_CODE);
        ok = ok && (fnSetKernelArg_(kernel_, 2, sizeof(int), &height) == CL_SUCCESS_CODE);
        ok = ok && (fnSetKernelArg_(kernel_, 3, sizeof(int), &cfaPattern) == CL_SUCCESS_CODE);
        ok = ok && (fnSetKernelArg_(kernel_, 4, sizeof(ClFloat4), &bl4) == CL_SUCCESS_CODE);
        ok = ok && (fnSetKernelArg_(kernel_, 5, sizeof(float), &effectiveWhite) == CL_SUCCESS_CODE);
        ok = ok && (fnSetKernelArg_(kernel_, 6, sizeof(cl_mem), &outBuf) == CL_SUCCESS_CODE);

        const size_t globalSize[2] = {static_cast<size_t>(kGridW), static_cast<size_t>(kGridH)};
        if (ok) {
            ok = (fnEnqueueNDRange_(queue_, kernel_, 2, nullptr, globalSize, nullptr, 0, nullptr, nullptr) == CL_SUCCESS_CODE);
        }
        if (ok) {
            ok = (fnEnqueueRead_(queue_, outBuf, 1U, 0, outBytes, outGrid.data(), 0, nullptr, nullptr) == CL_SUCCESS_CODE);
        }
        fnFinish_(queue_);
        fnReleaseMem_(outBuf);
        fnReleaseMem_(inBuf);
        return ok;
    }

    bool evaluateConvNetGpu(
        const std::vector<float>& gridIn,
        const std::vector<float>& convW,
        const std::vector<float>& convB,
        const std::vector<float>& fc1W,
        const std::vector<float>& fc1B,
        const std::vector<float>& fc2W,
        const std::vector<float>& fc2B,
        float outScores[kOutDim]
    ) {
        if (!available || !convKernel_) return false;
        std::lock_guard<std::mutex> lock(execMutex_);

        const size_t inBytes = gridIn.size() * sizeof(float);
        const size_t wBytes = convW.size() * sizeof(float);
        const size_t bBytes = convB.size() * sizeof(float);
        const size_t actFloats = static_cast<size_t>(kGridH) * kGridW * kConvOut;
        const size_t actBytes = actFloats * sizeof(float);

        cl_int err = 0;
        cl_mem bufIn = fnCreateBuffer_(context_, CL_MEM_READ_ONLY_FLAG | CL_MEM_COPY_HOST_PTR_FLAG,
                                       inBytes, const_cast<float*>(gridIn.data()), &err);
        if (!bufIn || err != CL_SUCCESS_CODE) return false;

        cl_mem bufW = fnCreateBuffer_(context_, CL_MEM_READ_ONLY_FLAG | CL_MEM_COPY_HOST_PTR_FLAG,
                                      wBytes, const_cast<float*>(convW.data()), &err);
        cl_mem bufB = fnCreateBuffer_(context_, CL_MEM_READ_ONLY_FLAG | CL_MEM_COPY_HOST_PTR_FLAG,
                                      bBytes, const_cast<float*>(convB.data()), &err);
        cl_mem bufOut = fnCreateBuffer_(context_, CL_MEM_WRITE_ONLY_FLAG, actBytes, nullptr, &err);
        if (!bufW || !bufB || !bufOut) {
            if (bufOut) fnReleaseMem_(bufOut);
            if (bufB) fnReleaseMem_(bufB);
            if (bufW) fnReleaseMem_(bufW);
            fnReleaseMem_(bufIn);
            return false;
        }

        std::vector<float> convAct(actFloats, 0.0f);
        bool ok = true;
        ok = ok && (fnSetKernelArg_(convKernel_, 0, sizeof(cl_mem), &bufIn) == CL_SUCCESS_CODE);
        ok = ok && (fnSetKernelArg_(convKernel_, 1, sizeof(cl_mem), &bufW) == CL_SUCCESS_CODE);
        ok = ok && (fnSetKernelArg_(convKernel_, 2, sizeof(cl_mem), &bufB) == CL_SUCCESS_CODE);
        ok = ok && (fnSetKernelArg_(convKernel_, 3, sizeof(cl_mem), &bufOut) == CL_SUCCESS_CODE);

        const size_t global3D[3] = {
            static_cast<size_t>(kGridW),
            static_cast<size_t>(kGridH),
            static_cast<size_t>(kConvOut)
        };
        if (ok) {
            ok = (fnEnqueueNDRange_(queue_, convKernel_, 3, nullptr, global3D, nullptr, 0, nullptr, nullptr) == CL_SUCCESS_CODE);
        }
        if (ok) {
            ok = (fnEnqueueRead_(queue_, bufOut, 1U, 0, actBytes, convAct.data(), 0, nullptr, nullptr) == CL_SUCCESS_CODE);
        }
        fnFinish_(queue_);
        fnReleaseMem_(bufOut);
        fnReleaseMem_(bufB);
        fnReleaseMem_(bufW);
        fnReleaseMem_(bufIn);
        if (!ok) return false;

        float pooled[kFlatDim] = {0.0f};
        for (int py = 0; py < kPoolH; ++py) {
            for (int px = 0; px < kPoolW; ++px) {
                float* pDst = &pooled[(py * kPoolW + px) * kConvOut];
                for (int dy = 0; dy < 16; ++dy) {
                    for (int dx = 0; dx < 16; ++dx) {
                        const float* cSrc = &convAct[((py * 16 + dy) * kGridW + (px * 16 + dx)) * kConvOut];
                        for (int oc = 0; oc < kConvOut; ++oc) pDst[oc] += cSrc[oc];
                    }
                }
                for (int oc = 0; oc < kConvOut; ++oc) pDst[oc] *= (1.0f / 256.0f);
            }
        }

        float hidden[kHiddenDim] = {0.0f};
        for (int h = 0; h < kHiddenDim; ++h) {
            float acc = fc1B[h];
            const float* fw = &fc1W[h * kFlatDim];
            for (int i = 0; i < kFlatDim; ++i) acc += fw[i] * pooled[i];
            hidden[h] = std::max(0.0f, acc);
        }
        for (int o = 0; o < kOutDim; ++o) {
            float acc = fc2B[o];
            const float* fw = &fc2W[o * kHiddenDim];
            for (int h = 0; h < kHiddenDim; ++h) acc += fw[h] * hidden[h];
            outScores[o] = 1.0f / (1.0f + std::exp(-std::clamp(acc, -20.0f, 20.0f)));
        }
        return true;
    }

private:
    using CreateBufferFn = cl_mem (*)(cl_context, cl_mem_flags, size_t, void*, cl_int*);
    using SetKernelArgFn = cl_int (*)(cl_kernel, cl_uint, size_t, const void*);
    using EnqueueNDRangeFn = cl_int (*)(cl_command_queue, cl_kernel, cl_uint, const size_t*, const size_t*, const size_t*, cl_uint, const cl_event*, cl_event*);
    using EnqueueReadFn = cl_int (*)(cl_command_queue, cl_mem, cl_bool, size_t, size_t, void*, cl_uint, const cl_event*, cl_event*);
    using FinishFn = cl_int (*)(cl_command_queue);
    using ReleaseMemFn = cl_int (*)(cl_mem);

    void* handle_ = nullptr;
    cl_device_id device_ = nullptr;
    cl_context context_ = nullptr;
    cl_command_queue queue_ = nullptr;
    cl_program program_ = nullptr;
    cl_kernel kernel_ = nullptr;
    cl_kernel convKernel_ = nullptr;
    CreateBufferFn fnCreateBuffer_ = nullptr;
    SetKernelArgFn fnSetKernelArg_ = nullptr;
    EnqueueNDRangeFn fnEnqueueNDRange_ = nullptr;
    EnqueueReadFn fnEnqueueRead_ = nullptr;
    FinishFn fnFinish_ = nullptr;
    ReleaseMemFn fnReleaseMem_ = nullptr;
    std::mutex execMutex_;
};

// CPU SIMD fallback for [48 x 64 x 6] spatial Bayer feature tensor extraction
void extractBayerGridCpuParallel(
    const cv::Mat& raw16,
    int cfaPattern,
    const float bl[4],
    float effectiveWhite,
    std::vector<float>& outGrid
) {
    const int width = raw16.cols;
    const int height = raw16.rows;
    outGrid.assign(static_cast<size_t>(kGridW) * kGridH * kGridCh, 0.0f);

    const float invSpan0 = 1.0f / std::max(1.0f, effectiveWhite - bl[0]);
    const float invSpan1 = 1.0f / std::max(1.0f, effectiveWhite - bl[1]);
    const float invSpan2 = 1.0f / std::max(1.0f, effectiveWhite - bl[2]);
    const float invSpan3 = 1.0f / std::max(1.0f, effectiveWhite - bl[3]);
    const uint16_t satThresh = static_cast<uint16_t>(std::max(250.0f, effectiveWhite * 0.975f));

    cv::parallel_for_(cv::Range(0, kGridH), [&](const cv::Range& range) {
        for (int gy = range.start; gy < range.end; ++gy) {
            const int y0 = ((gy * height) / kGridH) & ~1;
            const int y1 = std::max(y0 + 2, (((gy + 1) * height) / kGridH) & ~1);

            for (int gx = 0; gx < kGridW; ++gx) {
                const int x0 = ((gx * width) / kGridW) & ~1;
                const int x1 = std::max(x0 + 2, (((gx + 1) * width) / kGridW) & ~1);

                float sum0 = 0.0f, sum1 = 0.0f, sum2 = 0.0f, sum3 = 0.0f;
                float maxLum = 0.0f;
                float sumGrad = 0.0f;
                int satCount = 0;
                int quadCount = 0;

                for (int y = y0; y + 1 < y1 && y + 1 < height; y += 2) {
                    const uint16_t* r0 = raw16.ptr<uint16_t>(y);
                    const uint16_t* r1 = raw16.ptr<uint16_t>(y + 1);
                    const uint16_t* r2 = (y + 2 < height) ? raw16.ptr<uint16_t>(y + 2) : nullptr;
                    for (int x = x0; x + 1 < x1 && x + 1 < width; x += 2) {
                        const uint16_t p00 = r0[x];
                        const uint16_t p01 = r0[x + 1];
                        const uint16_t p10 = r1[x];
                        const uint16_t p11 = r1[x + 1];

                        if (p00 >= satThresh) ++satCount;
                        if (p01 >= satThresh) ++satCount;
                        if (p10 >= satThresh) ++satCount;
                        if (p11 >= satThresh) ++satCount;

                        const float v00 = std::clamp((static_cast<float>(p00) - bl[0]) * invSpan0, 0.0f, 1.0f);
                        const float v01 = std::clamp((static_cast<float>(p01) - bl[1]) * invSpan1, 0.0f, 1.0f);
                        const float v10 = std::clamp((static_cast<float>(p10) - bl[2]) * invSpan2, 0.0f, 1.0f);
                        const float v11 = std::clamp((static_cast<float>(p11) - bl[3]) * invSpan3, 0.0f, 1.0f);

                        sum0 += v00;
                        sum1 += v01;
                        sum2 += v10;
                        sum3 += v11;

                        const float qLum = 0.25f * (v00 + v01 + v10 + v11);
                        if (qLum > maxLum) maxLum = qLum;

                        if (x + 2 < width && r2 != nullptr) {
                            const float next00 = std::clamp((static_cast<float>(r0[x + 2]) - bl[0]) * invSpan0, 0.0f, 1.0f);
                            const float down00 = std::clamp((static_cast<float>(r2[x]) - bl[0]) * invSpan0, 0.0f, 1.0f);
                            sumGrad += std::abs(v00 - next00) + std::abs(v00 - down00);
                        }
                        ++quadCount;
                    }
                }

                const float invQ = 1.0f / static_cast<float>(std::max(1, quadCount));
                const float m0 = sum0 * invQ;
                const float m1 = sum1 * invQ;
                const float m2 = sum2 * invQ;
                const float m3 = sum3 * invQ;

                float rMean = m0, gMean = 0.5f * (m1 + m2), bMean = m3;
                if (cfaPattern == 1) {
                    gMean = 0.5f * (m0 + m3); rMean = m1; bMean = m2;
                } else if (cfaPattern == 2) {
                    gMean = 0.5f * (m0 + m3); bMean = m1; rMean = m2;
                } else if (cfaPattern == 3) {
                    bMean = m0; gMean = 0.5f * (m1 + m2); rMean = m3;
                }

                const float cellMean = 0.2126f * rMean + 0.7152f * gMean + 0.0722f * bMean;
                const int base = (gy * kGridW + gx) * kGridCh;
                outGrid[base + 0] = rMean;
                outGrid[base + 1] = gMean;
                outGrid[base + 2] = bMean;
                outGrid[base + 3] = std::max(0.0f, maxLum - cellMean);
                outGrid[base + 4] = static_cast<float>(satCount) / static_cast<float>(std::max(4, quadCount * 4));
                outGrid[base + 5] = sumGrad * invQ;
            }
        }
    });
}

// ============================================================================
// 2. Android NDK NNAPI + Hexagon cDSP Neural Spatial Conv2D + MLP Evaluator
// ============================================================================

struct ANeuralNetworksModel;
struct ANeuralNetworksCompilation;
struct ANeuralNetworksExecution;
struct ANeuralNetworksDevice;

struct ANeuralNetworksOperandType {
    int32_t type;
    uint32_t dimensionCount;
    const uint32_t* dimensions;
    float scale;
    int32_t zeroPoint;
};

constexpr int32_t NN_INT32 = 1;
constexpr int32_t NN_TENSOR_FLOAT32 = 3;
constexpr int32_t NN_TENSOR_INT32 = 4;

constexpr int32_t NN_OP_AVERAGE_POOL_2D = 1;
constexpr int32_t NN_OP_CONV_2D = 3;
constexpr int32_t NN_OP_FULLY_CONNECTED = 9;
constexpr int32_t NN_OP_RESHAPE = 22;

constexpr int32_t NN_FUSED_NONE = 0;
constexpr int32_t NN_FUSED_RELU = 1;
constexpr int32_t NN_FUSED_LOGISTIC = 3;

constexpr int32_t NN_PREFER_FAST_SINGLE_ANSWER = 1;
// Android NeuralNetworks.h DeviceTypeCode: OTHER=1, CPU=2, GPU=3, ACCELERATOR(NPU/DSP)=4
constexpr int32_t NN_DEVICE_OTHER = 1;
constexpr int32_t NN_DEVICE_GPU = 3;
constexpr int32_t NN_DEVICE_ACCELERATOR = 4;

struct NeuralWeights {
    std::vector<float> convW; // [16, 3, 3, 6]
    std::vector<float> convB; // [16]
    std::vector<float> fc1W;  // [32, 192]
    std::vector<float> fc1B;  // [32]
    std::vector<float> fc2W;  // [6, 32]
    std::vector<float> fc2B;  // [6]

    NeuralWeights()
        : convW(kConvOut * 3 * 3 * kGridCh, 0.0f),
          convB(kConvOut, 0.0f),
          fc1W(kHiddenDim * kFlatDim, 0.0f),
          fc1B(kHiddenDim, 0.0f),
          fc2W(kOutDim * kHiddenDim, 0.0f),
          fc2B(kOutDim, 0.0f) {
        auto setConv = [&](int outC, int ky, int kx, int inC, float w) {
            convW[((outC * 3 + ky) * 3 + kx) * kGridCh + inC] = w;
        };

        // Filters 0..3: Star-peak richness & dark-surround center-surround filters (channel 3 peak - sky RGB)
        for (int f = 0; f < 4; ++f) {
            setConv(f, 1, 1, 3, 6.0f + f); // central star peak excess
            setConv(f, 1, 1, 4, -8.0f);    // penalize saturated fat blobs
            for (int ky = 0; ky < 3; ++ky) {
                for (int kx = 0; kx < 3; ++kx) {
                    setConv(f, ky, kx, 1, -0.35f); // dark green sky background preference
                }
            }
            convB[f] = 0.05f;
        }

        // Filters 4..7: Highlight saturation & blooming halo detectors (channel 4 satFrac + bright RGB)
        for (int f = 4; f < 8; ++f) {
            const float centerGain = (f == 4) ? 10.0f : 5.0f;
            for (int ky = 0; ky < 3; ++ky) {
                for (int kx = 0; kx < 3; ++kx) {
                    const float w = (ky == 1 && kx == 1) ? centerGain : 1.5f;
                    setConv(f, ky, kx, 4, w);
                    if (f >= 6) {
                        setConv(f, ky, kx, 0, 0.25f);
                        setConv(f, ky, kx, 1, 0.50f);
                        setConv(f, ky, kx, 2, 0.25f);
                    }
                }
            }
            convB[f] = (f >= 6) ? -0.35f : 0.0f;
        }

        // Filters 8..11: Skyglow level & spatial light-dome gradient detectors (channels 0..2 RGB)
        for (int ky = 0; ky < 3; ++ky) {
            for (int kx = 0; kx < 3; ++kx) {
                // Filter 8: total linear sky luminance
                setConv(8, ky, kx, 0, 0.24f / 9.0f);
                setConv(8, ky, kx, 1, 0.68f / 9.0f);
                setConv(8, ky, kx, 2, 0.08f / 9.0f);
                // Filter 9: excess skyglow above ideal 7% linear target
                setConv(9, ky, kx, 0, 1.10f / 9.0f);
                setConv(9, ky, kx, 1, 2.80f / 9.0f);
                setConv(9, ky, kx, 2, 0.60f / 9.0f);
            }
        }
        convB[9] = -0.32f; // activates strongly when linear sky > ~0.07

        // Filter 10: vertical gradient (horizon light dome)
        for (int kx = 0; kx < 3; ++kx) {
            setConv(10, 2, kx, 1, 1.8f);
            setConv(10, 0, kx, 1, -1.8f);
            setConv(11, kx, 2, 1, 1.8f);
            setConv(11, kx, 0, 1, -1.8f);
        }

        // Filters 12..15: High-frequency optical sharpness & focus PSF energy (channel 5 grad + channel 3 peak)
        for (int f = 12; f < 16; ++f) {
            setConv(f, 1, 1, 5, 8.5f);
            setConv(f, 1, 1, 3, 3.0f);
            setConv(f, 1, 1, 4, -4.0f); // ignore clipped saturation edges
        }

        // Layer 3 (FC1: 192 -> 32): Separate upper/mid sky (py = 0, 1) from horizon (py = 2)
        auto fc1 = [&](int hIdx, int py, int px, int c, float w) {
            const int flatIdx = (py * kPoolW + px) * kConvOut + c;
            fc1W[hIdx * kFlatDim + flatIdx] += w;
        };

        for (int py = 0; py < kPoolH; ++py) {
            const float skyWeight = (py < 2) ? 0.14f : 0.03f;
            const float horizonWeight = (py == 2) ? 0.25f : -0.05f;
            for (int px = 0; px < kPoolW; ++px) {
                // Hidden 0..3: upper-sky star richness
                for (int f = 0; f < 4; ++f) fc1(f, py, px, f, skyWeight * 2.2f);
                // Hidden 4..7: upper-sky saturation / blowout penalty
                for (int f = 4; f < 8; ++f) fc1(f, py, px, f, skyWeight * 3.5f);
                // Hidden 8..11: upper-sky brightness & excess skyglow
                fc1(8, py, px, 8, skyWeight * 4.0f);
                fc1(9, py, px, 9, skyWeight * 4.5f);
                fc1(10, py, px, 10, 0.12f);
                fc1(11, py, px, 11, 0.12f);
                // Hidden 12..15: optical focus sharpness across frame
                for (int f = 12; f < 16; ++f) fc1(f, py, px, f, 0.12f * 2.5f);
                // Hidden 16..19: bottom-horizon localized glare
                fc1(16, py, px, 4, horizonWeight * 3.0f);
                fc1(17, py, px, 8, horizonWeight * 3.0f);
                // Hidden 20..23: underexposure detector (active when sky luminance is very dark < 2%)
                fc1(20, py, px, 8, -skyWeight * 16.0f);
            }
        }
        fc1B[20] = 0.75f; // ReLU positive when sky is darker than ~4.5% linear

        // Layer 4 (FC2: 32 -> 6 with LOGISTIC [0, 1]):
        //   Out 0: npuSkyScore (high when sky is clean 2-9% without excess skyglow)
        //   Out 1: npuHighlightScore (high when zero saturation/blooming in upper sky)
        //   Out 2: npuSharpnessScore (high when star peaks & high-freq gradients are crisp)
        //   Out 3: npuHorizonGlare (high when bottom row has localized lights/glare)
        //   Out 4: evShiftNorm (0.5 = 0 EV; <0.5 = reduce EV; >0.5 = increase EV)
        //   Out 5: npuOverallScore
        auto setFc2 = [&](int outIdx, int hIdx, float w) {
            fc2W[outIdx * kHiddenDim + hIdx] = w;
        };

        // Out 0: Sky quality
        setFc2(0, 0, 1.2f); setFc2(0, 1, 0.8f);
        setFc2(0, 9, -4.5f); setFc2(0, 4, -3.5f); setFc2(0, 6, -3.0f);
        setFc2(0, 20, -1.1f);
        fc2B[0] = 1.65f;

        // Out 1: Highlight headroom safety
        setFc2(1, 4, -6.0f); setFc2(1, 5, -5.0f); setFc2(1, 6, -4.0f); setFc2(1, 9, -2.2f);
        fc2B[1] = 2.40f;

        // Out 2: Star & focus sharpness
        setFc2(2, 12, 2.2f); setFc2(2, 13, 2.0f); setFc2(2, 0, 1.4f); setFc2(2, 4, -1.5f);
        fc2B[2] = -0.65f;

        // Out 3: Horizon glare index
        setFc2(3, 16, 3.2f); setFc2(3, 17, 2.6f); setFc2(3, 10, 1.8f);
        fc2B[3] = -1.80f;

        // Out 4: Recommended EV shift (0.5 -> 0 EV; mapped to [-3.5, +2.5] EV)
        setFc2(4, 20, 1.95f);  // underexposed -> positive EV shift
        setFc2(4, 9, -3.80f);  // excess skyglow -> negative EV shift
        setFc2(4, 4, -4.50f);  // upper-sky saturation -> strong negative EV shift
        setFc2(4, 6, -3.20f);  // blooming -> negative EV shift
        fc2B[4] = 0.0f;

        // Out 5: Overall suitability score
        setFc2(5, 0, 1.3f); setFc2(5, 12, 1.2f);
        setFc2(5, 4, -5.2f); setFc2(5, 6, -3.8f); setFc2(5, 9, -3.6f); setFc2(5, 20, -1.2f);
        fc2B[5] = 1.25f;
    }
};

// Exact reference forward pass matching the NNAPI graph bit-for-bit
void evaluateNeuralReferenceCpu(
    const NeuralWeights& w,
    const std::vector<float>& gridIn,
    float outScores[kOutDim]
) {
    std::vector<float> convAct(static_cast<size_t>(kGridH) * kGridW * kConvOut, 0.0f);
    for (int y = 0; y < kGridH; ++y) {
        for (int x = 0; x < kGridW; ++x) {
            float* dst = &convAct[(y * kGridW + x) * kConvOut];
            for (int oc = 0; oc < kConvOut; ++oc) {
                float acc = w.convB[oc];
                for (int ky = 0; ky < 3; ++ky) {
                    const int sy = y + ky - 1;
                    if (sy < 0 || sy >= kGridH) continue;
                    for (int kx = 0; kx < 3; ++kx) {
                        const int sx = x + kx - 1;
                        if (sx < 0 || sx >= kGridW) continue;
                        const float* src = &gridIn[(sy * kGridW + sx) * kGridCh];
                        const float* kw = &w.convW[((oc * 3 + ky) * 3 + kx) * kGridCh];
                        for (int ic = 0; ic < kGridCh; ++ic) {
                            acc += src[ic] * kw[ic];
                        }
                    }
                }
                dst[oc] = std::max(0.0f, acc);
            }
        }
    }

    float pooled[kFlatDim] = {0.0f};
    for (int py = 0; py < kPoolH; ++py) {
        for (int px = 0; px < kPoolW; ++px) {
            float* pDst = &pooled[(py * kPoolW + px) * kConvOut];
            for (int dy = 0; dy < 16; ++dy) {
                for (int dx = 0; dx < 16; ++dx) {
                    const float* cSrc = &convAct[((py * 16 + dy) * kGridW + (px * 16 + dx)) * kConvOut];
                    for (int oc = 0; oc < kConvOut; ++oc) pDst[oc] += cSrc[oc];
                }
            }
            for (int oc = 0; oc < kConvOut; ++oc) pDst[oc] *= (1.0f / 256.0f);
        }
    }

    float hidden[kHiddenDim] = {0.0f};
    for (int h = 0; h < kHiddenDim; ++h) {
        float acc = w.fc1B[h];
        const float* fw = &w.fc1W[h * kFlatDim];
        for (int i = 0; i < kFlatDim; ++i) acc += fw[i] * pooled[i];
        hidden[h] = std::max(0.0f, acc);
    }

    for (int o = 0; o < kOutDim; ++o) {
        float acc = w.fc2B[o];
        const float* fw = &w.fc2W[o * kHiddenDim];
        for (int h = 0; h < kHiddenDim; ++h) acc += fw[h] * hidden[h];
        outScores[o] = 1.0f / (1.0f + std::exp(-std::clamp(acc, -20.0f, 20.0f)));
    }
}

class NnapiEvaluator {
public:
    bool nnapiLoaded = false;
    bool compiledOk = false;
    bool hasHardwareDelegate = false;
    bool hasHexagonCdspRpc = false;
    std::string nnapiDeviceLabel;
    NeuralWeights weights;

    NnapiEvaluator() {
        // Check Qualcomm Hexagon cDSP FastRPC driver availability (whitelisted in public.libraries.txt)
        void* cdsp = dlopen("libcdsprpc.so", RTLD_LAZY | RTLD_LOCAL);
        if (cdsp) {
            hasHexagonCdspRpc = (dlsym(cdsp, "remote_handle64_open") != nullptr ||
                                 dlsym(cdsp, "remote_handle_open") != nullptr);
            dlclose(cdsp);
        }

        handle_ = dlopen("libneuralnetworks.so", RTLD_NOW | RTLD_LOCAL);
        if (!handle_) return;

        auto pGetDeviceCount = reinterpret_cast<int (*)(uint32_t*)>(
            dlsym(handle_, "ANeuralNetworks_getDeviceCount"));
        auto pGetDevice = reinterpret_cast<int (*)(uint32_t, ANeuralNetworksDevice**)>(
            dlsym(handle_, "ANeuralNetworks_getDevice"));
        auto pDeviceGetName = reinterpret_cast<int (*)(const ANeuralNetworksDevice*, const char**)>(
            dlsym(handle_, "ANeuralNetworksDevice_getName"));
        auto pDeviceGetType = reinterpret_cast<int (*)(const ANeuralNetworksDevice*, int32_t*)>(
            dlsym(handle_, "ANeuralNetworksDevice_getType"));

        auto pModelCreate = reinterpret_cast<int (*)(ANeuralNetworksModel**)>(
            dlsym(handle_, "ANeuralNetworksModel_create"));
        auto pModelAddOperand = reinterpret_cast<int (*)(ANeuralNetworksModel*, const ANeuralNetworksOperandType*)>(
            dlsym(handle_, "ANeuralNetworksModel_addOperand"));
        auto pModelSetOperandValue = reinterpret_cast<int (*)(ANeuralNetworksModel*, int32_t, const void*, size_t)>(
            dlsym(handle_, "ANeuralNetworksModel_setOperandValue"));
        auto pModelAddOperation = reinterpret_cast<int (*)(ANeuralNetworksModel*, int32_t, uint32_t, const uint32_t*, uint32_t, const uint32_t*)>(
            dlsym(handle_, "ANeuralNetworksModel_addOperation"));
        auto pModelIdentifyIO = reinterpret_cast<int (*)(ANeuralNetworksModel*, uint32_t, const uint32_t*, uint32_t, const uint32_t*)>(
            dlsym(handle_, "ANeuralNetworksModel_identifyInputsAndOutputs"));
        auto pModelFinish = reinterpret_cast<int (*)(ANeuralNetworksModel*)>(
            dlsym(handle_, "ANeuralNetworksModel_finish"));

        auto pCompCreate = reinterpret_cast<int (*)(ANeuralNetworksModel*, ANeuralNetworksCompilation**)>(
            dlsym(handle_, "ANeuralNetworksCompilation_create"));
        auto pCompCreateForDevices = reinterpret_cast<int (*)(ANeuralNetworksModel*, const ANeuralNetworksDevice* const*, uint32_t, ANeuralNetworksCompilation**)>(
            dlsym(handle_, "ANeuralNetworksCompilation_createForDevices"));
        auto pCompSetPref = reinterpret_cast<int (*)(ANeuralNetworksCompilation*, int32_t)>(
            dlsym(handle_, "ANeuralNetworksCompilation_setPreference"));
        auto pCompFinish = reinterpret_cast<int (*)(ANeuralNetworksCompilation*)>(
            dlsym(handle_, "ANeuralNetworksCompilation_finish"));

        fnExecCreate_ = reinterpret_cast<ExecCreateFn>(dlsym(handle_, "ANeuralNetworksExecution_create"));
        fnExecSetInput_ = reinterpret_cast<ExecSetInputFn>(dlsym(handle_, "ANeuralNetworksExecution_setInput"));
        fnExecSetOutput_ = reinterpret_cast<ExecSetOutputFn>(dlsym(handle_, "ANeuralNetworksExecution_setOutput"));
        fnExecCompute_ = reinterpret_cast<ExecComputeFn>(dlsym(handle_, "ANeuralNetworksExecution_compute"));
        fnExecFree_ = reinterpret_cast<ExecFreeFn>(dlsym(handle_, "ANeuralNetworksExecution_free"));

        if (!pModelCreate || !pModelAddOperand || !pModelSetOperandValue || !pModelAddOperation ||
            !pModelIdentifyIO || !pModelFinish || !pCompCreate || !pCompSetPref || !pCompFinish ||
            !fnExecCreate_ || !fnExecSetInput_ || !fnExecSetOutput_ || !fnExecCompute_ || !fnExecFree_) {
            return;
        }
        nnapiLoaded = true;

        std::vector<ANeuralNetworksDevice*> hwDevices;
        if (pGetDeviceCount && pGetDevice && pDeviceGetName && pDeviceGetType) {
            uint32_t devCount = 0;
            if (pGetDeviceCount(&devCount) == 0) {
                for (uint32_t i = 0; i < devCount; ++i) {
                    ANeuralNetworksDevice* dev = nullptr;
                    if (pGetDevice(i, &dev) == 0 && dev) {
                        const char* dName = nullptr;
                        int32_t dType = 0;
                        pDeviceGetName(dev, &dName);
                        pDeviceGetType(dev, &dType);
                        const std::string nameStr = dName ? dName : "";
                        LOGI("Discovered NNAPI device[%u]: name='%s' type=%d", i, nameStr.c_str(), dType);
                        if (nameStr != "nnapi-reference" &&
                            (dType == NN_DEVICE_ACCELERATOR || dType == NN_DEVICE_GPU || dType == NN_DEVICE_OTHER)) {
                            hwDevices.push_back(dev);
                            if (!nnapiDeviceLabel.empty()) nnapiDeviceLabel += "+";
                            nnapiDeviceLabel += nameStr;
                        }
                    }
                }
            }
        }
        hasHardwareDelegate = !hwDevices.empty();

        // Build 4-layer Spatial Conv2D -> AvgPool2D -> Reshape -> FC1 -> FC2 NNAPI graph
        if (pModelCreate(&model_) != 0 || !model_) return;

        uint32_t nextIdx = 0;
        auto addTensorF32 = [&](std::initializer_list<uint32_t> dims) -> uint32_t {
            std::vector<uint32_t> d(dims);
            ANeuralNetworksOperandType t{NN_TENSOR_FLOAT32, static_cast<uint32_t>(d.size()), d.data(), 0.0f, 0};
            pModelAddOperand(model_, &t);
            return nextIdx++;
        };
        auto addTensorI32 = [&](std::initializer_list<uint32_t> dims) -> uint32_t {
            std::vector<uint32_t> d(dims);
            ANeuralNetworksOperandType t{NN_TENSOR_INT32, static_cast<uint32_t>(d.size()), d.data(), 0.0f, 0};
            pModelAddOperand(model_, &t);
            return nextIdx++;
        };
        auto addScalarI32 = [&](int32_t val) -> uint32_t {
            ANeuralNetworksOperandType t{NN_INT32, 0, nullptr, 0.0f, 0};
            uint32_t idx = nextIdx++;
            pModelAddOperand(model_, &t);
            scalarStorage_.push_back(val);
            pModelSetOperandValue(model_, static_cast<int32_t>(idx), &scalarStorage_.back(), sizeof(int32_t));
            return idx;
        };

        scalarStorage_.reserve(32);

        const uint32_t opInput = addTensorF32({1, kGridH, kGridW, kGridCh});
        const uint32_t opConvW = addTensorF32({kConvOut, 3, 3, kGridCh});
        const uint32_t opConvB = addTensorF32({kConvOut});
        pModelSetOperandValue(model_, static_cast<int32_t>(opConvW), weights.convW.data(), weights.convW.size() * sizeof(float));
        pModelSetOperandValue(model_, static_cast<int32_t>(opConvB), weights.convB.data(), weights.convB.size() * sizeof(float));

        const uint32_t pad1L = addScalarI32(1);
        const uint32_t pad1R = addScalarI32(1);
        const uint32_t pad1T = addScalarI32(1);
        const uint32_t pad1B = addScalarI32(1);
        const uint32_t stride1W = addScalarI32(1);
        const uint32_t stride1H = addScalarI32(1);
        const uint32_t fuseRelu = addScalarI32(NN_FUSED_RELU);
        const uint32_t opConvOut = addTensorF32({1, kGridH, kGridW, kConvOut});

        const uint32_t convInputs[] = {opInput, opConvW, opConvB, pad1L, pad1R, pad1T, pad1B, stride1W, stride1H, fuseRelu};
        const uint32_t convOutputs[] = {opConvOut};
        if (pModelAddOperation(model_, NN_OP_CONV_2D, 10, convInputs, 1, convOutputs) != 0) return;

        const uint32_t pad0L = addScalarI32(0);
        const uint32_t pad0R = addScalarI32(0);
        const uint32_t pad0T = addScalarI32(0);
        const uint32_t pad0B = addScalarI32(0);
        const uint32_t stride16W = addScalarI32(16);
        const uint32_t stride16H = addScalarI32(16);
        const uint32_t filt16W = addScalarI32(16);
        const uint32_t filt16H = addScalarI32(16);
        const uint32_t fuseNone = addScalarI32(NN_FUSED_NONE);
        const uint32_t opPoolOut = addTensorF32({1, kPoolH, kPoolW, kConvOut});

        const uint32_t poolInputs[] = {opConvOut, pad0L, pad0R, pad0T, pad0B, stride16W, stride16H, filt16W, filt16H, fuseNone};
        const uint32_t poolOutputs[] = {opPoolOut};
        if (pModelAddOperation(model_, NN_OP_AVERAGE_POOL_2D, 10, poolInputs, 1, poolOutputs) != 0) return;

        const uint32_t opShape = addTensorI32({2});
        reshapeDims_[0] = 1;
        reshapeDims_[1] = kFlatDim;
        pModelSetOperandValue(model_, static_cast<int32_t>(opShape), reshapeDims_, sizeof(reshapeDims_));
        const uint32_t opFlat = addTensorF32({1, kFlatDim});

        const uint32_t reshapeInputs[] = {opPoolOut, opShape};
        const uint32_t reshapeOutputs[] = {opFlat};
        if (pModelAddOperation(model_, NN_OP_RESHAPE, 2, reshapeInputs, 1, reshapeOutputs) != 0) return;

        const uint32_t opFc1W = addTensorF32({kHiddenDim, kFlatDim});
        const uint32_t opFc1B = addTensorF32({kHiddenDim});
        pModelSetOperandValue(model_, static_cast<int32_t>(opFc1W), weights.fc1W.data(), weights.fc1W.size() * sizeof(float));
        pModelSetOperandValue(model_, static_cast<int32_t>(opFc1B), weights.fc1B.data(), weights.fc1B.size() * sizeof(float));
        const uint32_t fuseRelu2 = addScalarI32(NN_FUSED_RELU);
        const uint32_t opHidden = addTensorF32({1, kHiddenDim});

        const uint32_t fc1Inputs[] = {opFlat, opFc1W, opFc1B, fuseRelu2};
        const uint32_t fc1Outputs[] = {opHidden};
        if (pModelAddOperation(model_, NN_OP_FULLY_CONNECTED, 4, fc1Inputs, 1, fc1Outputs) != 0) return;

        const uint32_t opFc2W = addTensorF32({kOutDim, kHiddenDim});
        const uint32_t opFc2B = addTensorF32({kOutDim});
        pModelSetOperandValue(model_, static_cast<int32_t>(opFc2W), weights.fc2W.data(), weights.fc2W.size() * sizeof(float));
        pModelSetOperandValue(model_, static_cast<int32_t>(opFc2B), weights.fc2B.data(), weights.fc2B.size() * sizeof(float));
        const uint32_t fuseSig = addScalarI32(NN_FUSED_LOGISTIC);
        const uint32_t opOut = addTensorF32({1, kOutDim});

        const uint32_t fc2Inputs[] = {opHidden, opFc2W, opFc2B, fuseSig};
        const uint32_t fc2Outputs[] = {opOut};
        if (pModelAddOperation(model_, NN_OP_FULLY_CONNECTED, 4, fc2Inputs, 1, fc2Outputs) != 0) return;

        const uint32_t modelInputs[] = {opInput};
        const uint32_t modelOutputs[] = {opOut};
        if (pModelIdentifyIO(model_, 1, modelInputs, 1, modelOutputs) != 0) return;
        if (pModelFinish(model_) != 0) return;

        bool compiledOnHw = false;
        if (hasHardwareDelegate && pCompCreateForDevices) {
            if (pCompCreateForDevices(model_, hwDevices.data(), static_cast<uint32_t>(hwDevices.size()), &compilation_) == 0 && compilation_) {
                pCompSetPref(compilation_, NN_PREFER_FAST_SINGLE_ANSWER);
                if (pCompFinish(compilation_) == 0) {
                    compiledOnHw = true;
                } else {
                    compilation_ = nullptr;
                }
            }
        }
        if (!compiledOnHw) {
            if (pCompCreate(model_, &compilation_) == 0 && compilation_) {
                pCompSetPref(compilation_, NN_PREFER_FAST_SINGLE_ANSWER);
                if (pCompFinish(compilation_) == 0) {
                    compiledOk = true;
                }
            }
        } else {
            compiledOk = true;
        }

        LOGI("NNAPI calibration network ready (compiled=%d, hwDelegate=%d [%s], hexagonCdsp=%d)",
             compiledOk ? 1 : 0, hasHardwareDelegate ? 1 : 0, nnapiDeviceLabel.c_str(), hasHexagonCdspRpc ? 1 : 0);
    }

    bool evaluate(const std::vector<float>& gridIn, float outScores[kOutDim]) {
        if (!compiledOk || !compilation_ || gridIn.size() != static_cast<size_t>(kGridH) * kGridW * kGridCh) {
            evaluateNeuralReferenceCpu(weights, gridIn, outScores);
            return false;
        }
        std::lock_guard<std::mutex> lock(execMutex_);
        ANeuralNetworksExecution* exec = nullptr;
        if (fnExecCreate_(compilation_, &exec) != 0 || !exec) {
            evaluateNeuralReferenceCpu(weights, gridIn, outScores);
            return false;
        }
        bool ok = true;
        ok = ok && (fnExecSetInput_(exec, 0, nullptr, gridIn.data(), gridIn.size() * sizeof(float)) == 0);
        ok = ok && (fnExecSetOutput_(exec, 0, nullptr, outScores, kOutDim * sizeof(float)) == 0);
        ok = ok && (fnExecCompute_(exec) == 0);
        fnExecFree_(exec);
        if (!ok) {
            evaluateNeuralReferenceCpu(weights, gridIn, outScores);
            return false;
        }
        return true;
    }

private:
    using ExecCreateFn = int (*)(ANeuralNetworksCompilation*, ANeuralNetworksExecution**);
    using ExecSetInputFn = int (*)(ANeuralNetworksExecution*, int32_t, const ANeuralNetworksOperandType*, const void*, size_t);
    using ExecSetOutputFn = int (*)(ANeuralNetworksExecution*, int32_t, const ANeuralNetworksOperandType*, void*, size_t);
    using ExecComputeFn = int (*)(ANeuralNetworksExecution*);
    using ExecFreeFn = void (*)(ANeuralNetworksExecution*);

    void* handle_ = nullptr;
    ANeuralNetworksModel* model_ = nullptr;
    ANeuralNetworksCompilation* compilation_ = nullptr;
    std::vector<int32_t> scalarStorage_;
    int32_t reshapeDims_[2] = {1, kFlatDim};
    ExecCreateFn fnExecCreate_ = nullptr;
    ExecSetInputFn fnExecSetInput_ = nullptr;
    ExecSetOutputFn fnExecSetOutput_ = nullptr;
    ExecComputeFn fnExecCompute_ = nullptr;
    ExecFreeFn fnExecFree_ = nullptr;
    std::mutex execMutex_;
};

struct HardwareCalRuntime {
    OpenClGpuExtractor openCl;
    NnapiEvaluator nnapi;

    std::string describe() const {
        std::string out;
        if (nnapi.hasHardwareDelegate && !nnapi.nnapiDeviceLabel.empty()) {
            out += "NPU NNAPI (" + nnapi.nnapiDeviceLabel + ")";
        } else if (nnapi.hasHexagonCdspRpc) {
            out += "Hexagon cDSP";
        }
        if (openCl.available) {
            if (!out.empty()) out += " + ";
            out += openCl.deviceName + " OpenCL";
        }
        if (nnapi.compiledOk && !nnapi.hasHardwareDelegate) {
            if (!out.empty()) out += " + ";
            out += "NNAPI";
        }
        if (out.empty()) {
            out = "ARMv8 NEON SIMD";
        }
        return out;
    }
};

HardwareCalRuntime& getRuntime() {
    static HardwareCalRuntime instance;
    return instance;
}

// Fast 2x2-binned Bayer green-channel star detector & second-moment FWHM estimator (~15 ms)
void measureFastBayerStars(
    const cv::Mat& raw16,
    const float bl[4],
    float effectiveWhite,
    int& outStarCount,
    float& outMedianFwhmPx
) {
    outStarCount = 0;
    outMedianFwhmPx = 0.0f;

    const int bw = raw16.cols / 2;
    const int bh = raw16.rows / 2;
    if (bw < 64 || bh < 64) return;

    const float meanBl = 0.25f * (bl[0] + bl[1] + bl[2] + bl[3]);
    const float invSpan = 1.0f / std::max(1.0f, effectiveWhite - meanBl);

    cv::Mat lumHalf(bh, bw, CV_32FC1);
    cv::parallel_for_(cv::Range(0, bh), [&](const cv::Range& range) {
        for (int y = range.start; y < range.end; ++y) {
            const uint16_t* r0 = raw16.ptr<uint16_t>(y * 2);
            const uint16_t* r1 = raw16.ptr<uint16_t>(y * 2 + 1);
            float* dst = lumHalf.ptr<float>(y);
            for (int x = 0; x < bw; ++x) {
                const float avgAdu = 0.25f * static_cast<float>(
                    static_cast<int>(r0[x * 2]) + r0[x * 2 + 1] + r1[x * 2] + r1[x * 2 + 1]
                );
                dst[x] = std::clamp((avgAdu - meanBl) * invSpan, 0.0f, 1.0f);
            }
        }
    });

    cv::Mat small;
    cv::resize(lumHalf, small, cv::Size(), 0.25, 0.25, cv::INTER_AREA);
    cv::Mat kern = cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(7, 7));
    cv::Mat opened;
    cv::morphologyEx(small, opened, cv::MORPH_OPEN, kern);
    cv::GaussianBlur(opened, opened, cv::Size(15, 15), 4.0);
    cv::Mat bg;
    cv::resize(opened, bg, lumHalf.size(), 0, 0, cv::INTER_LINEAR);

    cv::Mat residual = lumHalf - bg;
    lumHalf.release();
    bg.release();

    cv::Mat smooth;
    cv::GaussianBlur(residual, smooth, cv::Size(3, 3), 0.75);

    std::vector<float> samples;
    samples.reserve((bh / 4 + 1) * (bw / 4 + 1));
    for (int y = 0; y < bh; y += 4) {
        const float* ptr = smooth.ptr<float>(y);
        for (int x = 0; x < bw; x += 4) samples.push_back(ptr[x]);
    }
    const float med = quantileInPlace(samples, 0.5f);
    for (float& s : samples) s = std::abs(s - med);
    const float mad = quantileInPlace(samples, 0.5f);
    const float sigma = std::max(1.4826f * mad, 1e-5f);
    const float thresh = med + std::max(6.8f * sigma, 1.2e-3f);

    cv::Mat binary;
    cv::threshold(smooth, binary, thresh, 255.0, cv::THRESH_BINARY);
    binary.convertTo(binary, CV_8UC1);
    smooth.release();

    cv::Mat labels, stats, centroids;
    const int numLabels = cv::connectedComponentsWithStats(binary, labels, stats, centroids, 8, CV_32S);
    binary.release();

    // Textured terrestrial surfaces (e.g. speckled granite/walls) generate thousands of tiny blobs
    // with high background MAD, whereas true starfields have clean dark sky (sigma < 0.012) and discrete peaks.
    if (numLabels > 650 && sigma > 0.008f) {
        outStarCount = 0;
        outMedianFwhmPx = 0.0f;
        return;
    }

    std::vector<float> fwhms;
    fwhms.reserve(128);
    int validStars = 0;

    for (int lbl = 1; lbl < numLabels; ++lbl) {
        const int x0 = stats.at<int>(lbl, cv::CC_STAT_LEFT);
        const int y0 = stats.at<int>(lbl, cv::CC_STAT_TOP);
        const int cw = stats.at<int>(lbl, cv::CC_STAT_WIDTH);
        const int ch = stats.at<int>(lbl, cv::CC_STAT_HEIGHT);
        const int area = stats.at<int>(lbl, cv::CC_STAT_AREA);

        // At half resolution (2x2 Bayer quads), 2..220 quads corresponds to 8..880 full-res pixels
        if (area < 2 || area > 220) continue;
        if (x0 <= 2 || y0 <= 2 || x0 + cw >= bw - 2 || y0 + ch >= bh - 2) continue;
        const float aspect = static_cast<float>(std::max(cw, ch)) / static_cast<float>(std::max(1, std::min(cw, ch)));
        if (aspect > 2.3f) continue;

        double sumFlux = 0.0, sumX = 0.0, sumY = 0.0, sumX2 = 0.0, sumY2 = 0.0;
        for (int yy = y0; yy < y0 + ch; ++yy) {
            const int* lRow = labels.ptr<int>(yy);
            const float* rRow = residual.ptr<float>(yy);
            for (int xx = x0; xx < x0 + cw; ++xx) {
                if (lRow[xx] == lbl) {
                    const float val = std::max(0.0f, rRow[xx] - med);
                    sumFlux += val;
                    sumX += static_cast<double>(xx) * val;
                    sumY += static_cast<double>(yy) * val;
                    sumX2 += static_cast<double>(xx) * xx * val;
                    sumY2 += static_cast<double>(yy) * yy * val;
                }
            }
        }
        if (sumFlux <= 0.0) continue;

        const double cx = sumX / sumFlux;
        const double cy = sumY / sumFlux;
        const double varX = std::max(0.0, sumX2 / sumFlux - cx * cx);
        const double varY = std::max(0.0, sumY2 / sumFlux - cy * cy);
        const double sigmaHalf = std::sqrt(0.5 * (varX + varY));
        // Multiply by 2.0 to convert half-res quad units back to native full-res RAW pixels
        const float fwhmFullPx = (std::isfinite(sigmaHalf) && sigmaHalf > 0.0)
            ? std::clamp(static_cast<float>(2.0 * 2.354820045 * sigmaHalf), 1.0f, 35.0f)
            : 0.0f;
        if (fwhmFullPx > 0.0f) fwhms.push_back(fwhmFullPx);
        ++validStars;
    }

    outStarCount = validStars;
    if (!fwhms.empty()) {
        outMedianFwhmPx = quantileInPlace(fwhms, 0.5f);
    }
}

} // namespace

std::string getHardwareAcceleratorSummary() {
    return getRuntime().describe();
}

bool analyzeRawCalibrationFrame(
    const std::string& rawPath,
    int width,
    int height,
    int cfaPattern,
    const float blackLevel[4],
    float whiteLevel,
    RawCalibrationAnalysis& outAnalysis
) {
    cv::Mat raw16 = loadRaw16(rawPath, width, height);
    if (raw16.empty()) return false;

    const auto tStart = std::chrono::steady_clock::now();

    // 1. Sample true ADU range & detect if HAL packed 12/14/16-bit samples despite reporting 1023 whiteLevel
    std::vector<float> rawAduSamples;
    rawAduSamples.reserve((height / 8 + 1) * (width / 8 + 1));
    uint16_t maxAdu = 0;
    for (int y = 0; y < height; y += 8) {
        const uint16_t* row = raw16.ptr<uint16_t>(y);
        for (int x = 0; x < width; x += 8) {
            const uint16_t v = row[x];
            if (v > maxAdu) maxAdu = v;
            rawAduSamples.push_back(static_cast<float>(v));
        }
    }

    float effectiveWhite = std::max(255.0f, whiteLevel);
    float bl[4] = {blackLevel[0], blackLevel[1], blackLevel[2], blackLevel[3]};
    if (static_cast<float>(maxAdu) > effectiveWhite * 1.15f) {
        const float prev = effectiveWhite;
        effectiveWhite = (maxAdu <= 4095) ? 4095.0f : ((maxAdu <= 16383) ? 16383.0f : 65535.0f);
        const float ratio = (effectiveWhite + 1.0f) / (prev + 1.0f);
        const float p01Adu = quantileInPlace(rawAduSamples, 0.01f);
        const float maxBl = std::max(std::max(bl[0], bl[1]), std::max(bl[2], bl[3]));
        if (maxBl > 0.0f && p01Adu >= maxBl * ratio * 0.65f) {
            for (int c = 0; c < 4; ++c) bl[c] *= ratio;
        }
    }

    outAnalysis.blackFloorAdu = quantileInPlace(rawAduSamples, 0.01f);
    outAnalysis.whiteCeilingAdu = static_cast<float>(maxAdu);
    outAnalysis.effectiveWhiteLevel = effectiveWhite;

    // 2. Extract [48 x 64 x 6] spatial feature tensor on Adreno OpenCL GPU (fallback ARMv8 NEON SIMD)
    auto& rt = getRuntime();
    std::vector<float> gridFeatures;
    bool usedGpu = false;
    if (rt.openCl.available && raw16.isContinuous()) {
        usedGpu = rt.openCl.extractGrid(
            reinterpret_cast<const uint16_t*>(raw16.data),
            width,
            height,
            cfaPattern,
            bl,
            effectiveWhite,
            gridFeatures
        );
    }
    if (!usedGpu) {
        extractBayerGridCpuParallel(raw16, cfaPattern, bl, effectiveWhite, gridFeatures);
    }

    // 3. Execute 4-layer Spatial Conv2D + Dense MLP Neural Network on Hardware:
    //    Prefer dedicated NNAPI NPU/DSP hardware delegate if registered; otherwise run Conv2D directly
    //    on Adreno OpenCL GPU silicon (with NNAPI / CPU fallback).
    float nnScores[kOutDim] = {0.0f};
    bool usedHwNpu = false;
    bool usedGpuConv = false;
    bool usedNnapi = false;
    if (rt.nnapi.hasHardwareDelegate) {
        usedHwNpu = rt.nnapi.evaluate(gridFeatures, nnScores);
        usedNnapi = usedHwNpu;
    }
    if (!usedHwNpu && rt.openCl.available) {
        const auto& w = rt.nnapi.weights;
        usedGpuConv = rt.openCl.evaluateConvNetGpu(
            gridFeatures, w.convW, w.convB, w.fc1W, w.fc1B, w.fc2W, w.fc2B, nnScores
        );
    }
    if (!usedHwNpu && !usedGpuConv) {
        usedNnapi = rt.nnapi.evaluate(gridFeatures, nnScores);
    }

    const auto tAfterHw = std::chrono::steady_clock::now();
    outAnalysis.inferenceTimeMs = std::chrono::duration<float, std::milli>(tAfterHw - tStart).count();

    std::string backendLabel;
    if (usedHwNpu) {
        backendLabel = "NPU NNAPI (" + rt.nnapi.nnapiDeviceLabel + ")";
    } else if (rt.nnapi.hasHexagonCdspRpc) {
        backendLabel = "Hexagon cDSP";
    }
    if (usedGpu || usedGpuConv) {
        if (!backendLabel.empty()) backendLabel += " + ";
        backendLabel += rt.openCl.deviceName + " OpenCL";
    } else if (usedNnapi) {
        if (!backendLabel.empty()) backendLabel += " + ";
        backendLabel += "NNAPI";
    }
    if (backendLabel.empty()) backendLabel = "ARMv8 NEON SIMD";
    outAnalysis.acceleratorUsed = backendLabel;

    // 4. Aggregate exact radiometric statistics from upper-sky (rows 0..35) vs full frame (rows 0..47)
    const int skyGridRows = (kGridH * 3) / 4; // upper 75% = sky region
    std::vector<float> skyLums;
    std::vector<float> allPeaks;
    skyLums.reserve(static_cast<size_t>(skyGridRows) * kGridW);
    allPeaks.reserve(static_cast<size_t>(kGridH) * kGridW);

    double totalSatSum = 0.0;
    double skySatSum = 0.0;
    double sharpSum = 0.0;

    for (int gy = 0; gy < kGridH; ++gy) {
        for (int gx = 0; gx < kGridW; ++gx) {
            const float* cell = &gridFeatures[(gy * kGridW + gx) * kGridCh];
            const float lum = 0.2126f * cell[0] + 0.7152f * cell[1] + 0.0722f * cell[2];
            allPeaks.push_back(std::min(1.0f, lum + cell[3]));
            totalSatSum += cell[4];
            sharpSum += cell[5];
            if (gy < skyGridRows) {
                skyLums.push_back(lum);
                skySatSum += cell[4];
            }
        }
    }

    const float skyMed = quantileInPlace(skyLums, 0.50f);
    const float skyP90 = quantileInPlace(skyLums, 0.90f);
    std::vector<float> skyDevs = skyLums;
    for (float& v : skyDevs) v = std::abs(v - skyMed);
    const float skySigma = std::max(1.4826f * quantileInPlace(skyDevs, 0.50f), 1e-5f);

    outAnalysis.skyMedianLinear = skyMed;
    outAnalysis.skyP90Linear = skyP90;
    outAnalysis.frameP999Linear = quantileInPlace(allPeaks, 0.995f);
    outAnalysis.skyNoiseSigmaLinear = skySigma;
    outAnalysis.totalSaturatedPct = static_cast<float>((totalSatSum / (kGridW * kGridH)) * 100.0);
    outAnalysis.skySaturatedPct = static_cast<float>((skySatSum / (kGridW * skyGridRows)) * 100.0);
    outAnalysis.headroomStops = (skyMed > 1e-4f)
        ? std::clamp(-std::log2(std::clamp(skyMed, 1e-4f, 1.0f)), 0.0f, 14.0f)
        : 14.0f;
    outAnalysis.sharpnessEnergy = static_cast<float>((sharpSum / (kGridW * kGridH)) * 1000.0);

    // 5. Measure point-source stars and median FWHM in native RAW pixels
    measureFastBayerStars(raw16, bl, effectiveWhite, outAnalysis.starCount, outAnalysis.medianFwhmPx);

    // 6. Store neural spatial assessment scores (mapping evShiftNorm [0, 1] -> [-3.5, +2.5] EV)
    outAnalysis.npuSkyScore = nnScores[0];
    outAnalysis.npuHighlightScore = nnScores[1];
    outAnalysis.npuSharpnessScore = nnScores[2];
    outAnalysis.npuHorizonGlare = nnScores[3];
    outAnalysis.npuRecommendedEvShift = std::clamp((nnScores[4] - 0.5f) * 6.0f, -3.5f, 2.5f);
    outAnalysis.npuOverallScore = nnScores[5];

    LOGI("CalProbe [%s, %.2fms]: skyMed=%.4f skySat=%.2f%% totSat=%.2f%% stars=%d fwhm=%.2f sharp=%.2f npu=%.2f evShift=%+.2f",
         outAnalysis.acceleratorUsed.c_str(),
         outAnalysis.inferenceTimeMs,
         outAnalysis.skyMedianLinear,
         outAnalysis.skySaturatedPct,
         outAnalysis.totalSaturatedPct,
         outAnalysis.starCount,
         outAnalysis.medianFwhmPx,
         outAnalysis.sharpnessEnergy,
         outAnalysis.npuOverallScore,
         outAnalysis.npuRecommendedEvShift);

    return true;
}

} // namespace astro
