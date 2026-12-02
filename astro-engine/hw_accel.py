"""
Hardware Acceleration Layer for AstroObservatory Scientific Engine (OpenCL GPU + Auto CPU Fallback).

Design goals:
- Zero external Python dependencies: binds directly to the system OpenCL runtime
  (OpenCL.dll on Windows, libOpenCL.so on Linux, OpenCL.framework on macOS) via ctypes.
- Works across GPU vendors (Qualcomm Adreno / Snapdragon ARM64, NVIDIA, AMD, Intel)
  using pure IEEE-754 float32 OpenCL kernels (no cl_khr_fp64 dependency).
- Strict runtime safety & automatic fallback: if no GPU/OpenCL runtime exists, if a
  buffer exceeds device limits, or if any GPU operation raises an error at runtime,
  the engine logs the reason and transparently falls back to CPU NumPy/OpenCV.
- Supports live mode switching ("auto" | "gpu" | "cpu") via environment variable
  ASTRO_ACCEL_MODE, persisted config (data/hardware_config.json), or FastAPI endpoint.
"""

from __future__ import annotations

import ctypes
import json
import math
import os
from pathlib import Path
import platform
import sys
import threading
import traceback
from typing import Any, Dict, List, Optional, Tuple

import cv2
import numpy as np

import config

# ---------------------------------------------------------------------------
# OpenCL Constants
# ---------------------------------------------------------------------------
CL_SUCCESS = 0

CL_PLATFORM_VERSION = 0x0901
CL_PLATFORM_NAME = 0x0902
CL_PLATFORM_VENDOR = 0x0903

CL_DEVICE_TYPE_CPU = 1 << 1
CL_DEVICE_TYPE_GPU = 1 << 2
CL_DEVICE_TYPE_ACCELERATOR = 1 << 3
CL_DEVICE_TYPE_ALL = 0xFFFFFFFF

CL_DEVICE_TYPE = 0x1000
CL_DEVICE_MAX_COMPUTE_UNITS = 0x1002
CL_DEVICE_MAX_WORK_GROUP_SIZE = 0x1004
CL_DEVICE_MAX_MEM_ALLOC_SIZE = 0x1010
CL_DEVICE_GLOBAL_MEM_SIZE = 0x101F
CL_DEVICE_NAME = 0x102B
CL_DEVICE_VENDOR = 0x102C
CL_DRIVER_VERSION = 0x102D
CL_DEVICE_VERSION = 0x102F
CL_DEVICE_EXTENSIONS = 0x1030

CL_PROGRAM_BUILD_LOG = 0x1183

CL_MEM_READ_WRITE = 1 << 0
CL_MEM_WRITE_ONLY = 1 << 1
CL_MEM_READ_ONLY = 1 << 2
CL_MEM_COPY_HOST_PTR = 1 << 5

CL_TRUE = 1

VALID_MODES = ("auto", "gpu", "cpu")
SKY_BG_UINT8 = np.array([5, 7, 12], dtype=np.uint8)

# ---------------------------------------------------------------------------
# OpenCL C Kernels (pure float32, IEEE-754 safe, compatible with OpenCL 1.2+)
# ---------------------------------------------------------------------------
_OPENCL_KERNEL_SOURCE = r"""
#define PI_F 3.14159265358979323846f
#define RAD2DEG_F 57.2957795130823208768f

inline float srgb_to_lin_scalar(float x) {
    x = clamp(x, 0.0f, 1.0f);
    return (x <= 0.04045f) ? (x / 12.92f) : pow((x + 0.055f) / 1.055f, 2.4f);
}

inline float lin_to_srgb_scalar(float x) {
    x = clamp(x, 0.0f, 1.0f);
    return (x <= 0.0031308f) ? (12.92f * x) : (1.055f * pow(fmax(x, 1e-7f), 1.0f / 2.4f) - 0.055f);
}

inline float lanczos4_w(float d) {
    float ad = fabs(d);
    if (ad < 1e-6f) return 1.0f;
    if (ad >= 4.0f) return 0.0f;
    float pid = PI_F * d;
    float pid4 = pid * 0.25f;
    return (sin(pid) * sin(pid4)) / (pid * pid4);
}

__kernel void srgb_to_linear_buf(
    __global const float* src,
    __global float* dst,
    const int n
) {
    int i = get_global_id(0);
    if (i >= n) return;
    dst[i] = srgb_to_lin_scalar(src[i]);
}

__kernel void linear_to_srgb_buf(
    __global const float* src,
    __global float* dst,
    const int n
) {
    int i = get_global_id(0);
    if (i >= n) return;
    dst[i] = lin_to_srgb_scalar(src[i]);
}

// Bilinearly upsample small RGB background (sw x sh) and subtract from full RGB (w x h)
// Writes valid_mask (> 1e-6) and stride-4 subsampled lum & sub_rgb for fast robust stats on CPU.
__kernel void bg_subtract_and_luma(
    __global const float* img_rgb,
    __global const float* bg_small_rgb,
    __global float* sub_rgb,
    __global float* out_lum_ds,
    __global float* out_sub_ds,
    __global uchar* out_valid,
    const int w,
    const int h,
    const int sw,
    const int sh,
    const int ds_w
) {
    int x = get_global_id(0);
    int y = get_global_id(1);
    if (x >= w || y >= h) return;

    float sx = ((float)x + 0.5f) * ((float)sw / (float)w) - 0.5f;
    float sy = ((float)y + 0.5f) * ((float)sh / (float)h) - 0.5f;
    sx = clamp(sx, 0.0f, (float)(sw - 1));
    sy = clamp(sy, 0.0f, (float)(sh - 1));

    int x0 = (int)floor(sx);
    int y0 = (int)floor(sy);
    int x1 = min(x0 + 1, sw - 1);
    int y1 = min(y0 + 1, sh - 1);
    float fx = sx - (float)x0;
    float fy = sy - (float)y0;
    float w00 = (1.0f - fx) * (1.0f - fy);
    float w10 = fx * (1.0f - fy);
    float w01 = (1.0f - fx) * fy;
    float w11 = fx * fy;

    int i00 = (y0 * sw + x0) * 3;
    int i10 = (y0 * sw + x1) * 3;
    int i01 = (y1 * sw + x0) * 3;
    int i11 = (y1 * sw + x1) * 3;

    int p = y * w + x;
    int p3 = p * 3;
    float r_in = img_rgb[p3];
    float g_in = img_rgb[p3 + 1];
    float b_in = img_rgb[p3 + 2];

    float max_in = fmax(r_in, fmax(g_in, b_in));
    out_valid[p] = (max_in > 1e-6f) ? (uchar)1 : (uchar)0;

    float bg_r = w00 * bg_small_rgb[i00]     + w10 * bg_small_rgb[i10]     + w01 * bg_small_rgb[i01]     + w11 * bg_small_rgb[i11];
    float bg_g = w00 * bg_small_rgb[i00 + 1] + w10 * bg_small_rgb[i10 + 1] + w01 * bg_small_rgb[i01 + 1] + w11 * bg_small_rgb[i11 + 1];
    float bg_b = w00 * bg_small_rgb[i00 + 2] + w10 * bg_small_rgb[i10 + 2] + w01 * bg_small_rgb[i01 + 2] + w11 * bg_small_rgb[i11 + 2];

    float sr = fmax(0.0f, r_in - bg_r);
    float sg = fmax(0.0f, g_in - bg_g);
    float sb = fmax(0.0f, b_in - bg_b);

    sub_rgb[p3]     = sr;
    sub_rgb[p3 + 1] = sg;
    sub_rgb[p3 + 2] = sb;

    if ((x & 3) == 0 && (y & 3) == 0) {
        int dp = (y >> 2) * ds_w + (x >> 2);
        out_lum_ds[dp] = 0.2126f * sr + 0.7152f * sg + 0.0722f * sb;
        int dp3 = dp * 3;
        out_sub_ds[dp3]     = sr;
        out_sub_ds[dp3 + 1] = sg;
        out_sub_ds[dp3 + 2] = sb;
    }
}

// Fused pedestal subtract -> normalize -> Asinh stretch -> SKY_PEDESTAL -> sRGB-to-Linear -> mask
__kernel void asinh_stretch_to_linear(
    __global const float* sub_rgb,
    __global const uchar* valid_mask,
    __global float* out_lin_rgb,
    const int n_pixels,
    const float floor_val,
    const float inv_hi,
    const float beta,
    const float inv_asinh_beta,
    const float sky_pedestal
) {
    int p = get_global_id(0);
    if (p >= n_pixels) return;
    int p3 = p * 3;
    if (valid_mask[p] == 0) {
        out_lin_rgb[p3]     = 0.0f;
        out_lin_rgb[p3 + 1] = 0.0f;
        out_lin_rgb[p3 + 2] = 0.0f;
        return;
    }

    float scale = 1.0f - sky_pedestal;
    for (int c = 0; c < 3; ++c) {
        float clean = fmax(0.0f, sub_rgb[p3 + c] - floor_val);
        float norm = clamp(clean * inv_hi, 0.0f, 1.0f);
        float disp = asinh(beta * norm) * inv_asinh_beta;
        disp = clamp(disp * scale + sky_pedestal, 0.0f, 1.0f);
        out_lin_rgb[p3 + c] = srgb_to_lin_scalar(disp);
    }
}

// Fused non-linear (8-bit sRGB) haze neutralization + sRGB-to-Linear + valid mask
__kernel void prepare_srgb_capture(
    __global const float* img_rgb,
    __global const float* bg_small_rgb,
    __global float* out_lin_rgb,
    __global uchar* out_valid,
    const int w,
    const int h,
    const int sw,
    const int sh,
    const int apply_haze_sub
) {
    int x = get_global_id(0);
    int y = get_global_id(1);
    if (x >= w || y >= h) return;

    int p = y * w + x;
    int p3 = p * 3;
    float r = img_rgb[p3];
    float g = img_rgb[p3 + 1];
    float b = img_rgb[p3 + 2];
    uchar valid = (fmax(r, fmax(g, b)) > 1e-6f) ? (uchar)1 : (uchar)0;
    out_valid[p] = valid;

    if (valid == 0) {
        out_lin_rgb[p3]     = 0.0f;
        out_lin_rgb[p3 + 1] = 0.0f;
        out_lin_rgb[p3 + 2] = 0.0f;
        return;
    }

    if (apply_haze_sub != 0) {
        float sx = clamp(((float)x + 0.5f) * ((float)sw / (float)w) - 0.5f, 0.0f, (float)(sw - 1));
        float sy = clamp(((float)y + 0.5f) * ((float)sh / (float)h) - 0.5f, 0.0f, (float)(sh - 1));
        int x0 = (int)floor(sx);
        int y0 = (int)floor(sy);
        int x1 = min(x0 + 1, sw - 1);
        int y1 = min(y0 + 1, sh - 1);
        float fx = sx - (float)x0;
        float fy = sy - (float)y0;
        float w00 = (1.0f - fx) * (1.0f - fy);
        float w10 = fx * (1.0f - fy);
        float w01 = (1.0f - fx) * fy;
        float w11 = fx * fy;
        int i00 = (y0 * sw + x0) * 3;
        int i10 = (y0 * sw + x1) * 3;
        int i01 = (y1 * sw + x0) * 3;
        int i11 = (y1 * sw + x1) * 3;

        float bgr = w00 * bg_small_rgb[i00]     + w10 * bg_small_rgb[i10]     + w01 * bg_small_rgb[i01]     + w11 * bg_small_rgb[i11];
        float bgg = w00 * bg_small_rgb[i00 + 1] + w10 * bg_small_rgb[i10 + 1] + w01 * bg_small_rgb[i01 + 1] + w11 * bg_small_rgb[i11 + 1];
        float bgb = w00 * bg_small_rgb[i00 + 2] + w10 * bg_small_rgb[i10 + 2] + w01 * bg_small_rgb[i01 + 2] + w11 * bg_small_rgb[i11 + 2];

        r = clamp(r - fmax(0.0f, bgr - 0.07f) * 0.75f, 0.0f, 1.0f);
        g = clamp(g - fmax(0.0f, bgg - 0.07f) * 0.75f, 0.0f, 1.0f);
        b = clamp(b - fmax(0.0f, bgb - 0.07f) * 0.75f, 0.0f, 1.0f);
    }

    out_lin_rgb[p3]     = srgb_to_lin_scalar(r);
    out_lin_rgb[p3 + 1] = srgb_to_lin_scalar(g);
    out_lin_rgb[p3 + 2] = srgb_to_lin_scalar(b);
}

// Evaluate SIP distortion (2nd-order 3 terms or 3rd-order 7 terms)
inline void eval_sip(
    float u, float v,
    const float inv_norm,
    const int sip_terms,
    __constant const float* a_sip,
    __constant const float* b_sip,
    float* out_du, float* out_dv
) {
    float un = u * inv_norm;
    float vn = v * inv_norm;
    float u2 = un * un;
    float uv = un * vn;
    float v2 = vn * vn;
    float du = a_sip[0] * u2 + a_sip[1] * uv + a_sip[2] * v2;
    float dv = b_sip[0] * u2 + b_sip[1] * uv + b_sip[2] * v2;
    if (sip_terms >= 7) {
        float u3 = u2 * un;
        float u2v = u2 * vn;
        float uv2 = un * v2;
        float v3 = v2 * vn;
        du += a_sip[3] * u3 + a_sip[4] * u2v + a_sip[5] * uv2 + a_sip[6] * v3;
        dv += b_sip[3] * u3 + b_sip[4] * u2v + b_sip[5] * uv2 + b_sip[6] * v3;
    }
    *out_du = du;
    *out_dv = dv;
}

// Standalone WCS TAN-SIP grid projection: (ra_1d, dec_1d) -> (out_x, out_y)
__kernel void wcs_world_to_pixel_grid_kernel(
    __global const float* sin_d_arr,
    __global const float* cos_d_arr,
    __global const float* sin_dra_arr,
    __global const float* cos_dra_arr,
    __constant const float* a_sip,
    __constant const float* b_sip,
    __global float* out_x,
    __global float* out_y,
    const int grid_w,
    const int grid_h,
    const int img_w,
    const int img_h,
    const float sin_d0,
    const float cos_d0,
    const float cd_inv00,
    const float cd_inv01,
    const float cd_inv10,
    const float cd_inv11,
    const float crpix_x,
    const float crpix_y,
    const float inv_sip_norm,
    const int sip_terms,
    const float sip_pad
) {
    int gx = get_global_id(0);
    int gy = get_global_id(1);
    if (gx >= grid_w || gy >= grid_h) return;

    int idx = gy * grid_w + gx;
    float sin_d = sin_d_arr[gy];
    float cos_d = cos_d_arr[gy];
    float sin_dra = sin_dra_arr[gx];
    float cos_dra = cos_dra_arr[gx];

    float cos_d_cos_dra = cos_d * cos_dra;
    float dot = sin_d0 * sin_d + cos_d0 * cos_d_cos_dra;
    if (!(dot > 1e-4f)) {
        out_x[idx] = NAN;
        out_y[idx] = NAN;
        return;
    }

    float inv_dot = RAD2DEG_F / dot;
    float xi = (cos_d * sin_dra) * inv_dot;
    float eta = (cos_d0 * sin_d - sin_d0 * cos_d_cos_dra) * inv_dot;

    float up = cd_inv00 * xi + cd_inv01 * eta;
    float vp = cd_inv10 * xi + cd_inv11 * eta;

    if (sip_terms <= 0) {
        out_x[idx] = up + crpix_x;
        out_y[idx] = vp + crpix_y;
        return;
    }

    float lin_x = up + crpix_x;
    float lin_y = vp + crpix_y;
    if (lin_x < -sip_pad || lin_x > (float)img_w + sip_pad ||
        lin_y < -sip_pad || lin_y > (float)img_h + sip_pad) {
        out_x[idx] = NAN;
        out_y[idx] = NAN;
        return;
    }

    float u = up;
    float v = vp;
    for (int iter = 0; iter < 6; ++iter) {
        float du, dv;
        eval_sip(u, v, inv_sip_norm, sip_terms, a_sip, b_sip, &du, &dv);
        float new_u = up - clamp(du, -200.0f, 200.0f);
        float new_v = vp - clamp(dv, -200.0f, 200.0f);
        float step = fmax(fabs(new_u - u), fabs(new_v - v));
        u = new_u;
        v = new_v;
        if (step < 1e-4f) break;
    }
    out_x[idx] = u + crpix_x;
    out_y[idx] = v + crpix_y;
}

// FUSED WCS TAN-SIP projection + Lanczos4 RGB remap + Bilinear feather remap
// Reads from a capture-resident float4 buffer (R, G, B, feather) uploaded ONCE per capture!
__kernel void wcs_project_lanczos4_chunk(
    __global const float4* src_rgba,
    __global const float* sin_d_arr,
    __global const float* cos_d_arr,
    __global const float* sin_dra_arr,
    __global const float* cos_dra_arr,
    __constant const float* a_sip,
    __constant const float* b_sip,
    __global float* out_rgb,
    __global float* out_feather,
    __global volatile int* out_valid_count,
    const int cs,
    const int src_w,
    const int src_h,
    const float sin_d0,
    const float cos_d0,
    const float cd_inv00,
    const float cd_inv01,
    const float cd_inv10,
    const float cd_inv11,
    const float crpix_x,
    const float crpix_y,
    const float inv_sip_norm,
    const int sip_terms,
    const float sip_pad
) {
    int gx = get_global_id(0);
    int gy = get_global_id(1);
    if (gx >= cs || gy >= cs) return;

    int idx = gy * cs + gx;
    int idx3 = idx * 3;

    float sin_d = sin_d_arr[gy];
    float cos_d = cos_d_arr[gy];
    float sin_dra = sin_dra_arr[gx];
    float cos_dra = cos_dra_arr[gx];

    float cos_d_cos_dra = cos_d * cos_dra;
    float dot = sin_d0 * sin_d + cos_d0 * cos_d_cos_dra;
    if (!(dot > 1e-4f)) {
        out_rgb[idx3] = 0.0f;
        out_rgb[idx3 + 1] = 0.0f;
        out_rgb[idx3 + 2] = 0.0f;
        out_feather[idx] = 0.0f;
        return;
    }

    float inv_dot = RAD2DEG_F / dot;
    float xi = (cos_d * sin_dra) * inv_dot;
    float eta = (cos_d0 * sin_d - sin_d0 * cos_d_cos_dra) * inv_dot;

    float up = cd_inv00 * xi + cd_inv01 * eta;
    float vp = cd_inv10 * xi + cd_inv11 * eta;

    float sx = up + crpix_x;
    float sy = vp + crpix_y;

    if (sip_terms > 0) {
        if (sx < -sip_pad || sx > (float)src_w + sip_pad ||
            sy < -sip_pad || sy > (float)src_h + sip_pad) {
            out_rgb[idx3] = 0.0f;
            out_rgb[idx3 + 1] = 0.0f;
            out_rgb[idx3 + 2] = 0.0f;
            out_feather[idx] = 0.0f;
            return;
        }
        float u = up;
        float v = vp;
        for (int iter = 0; iter < 6; ++iter) {
            float du, dv;
            eval_sip(u, v, inv_sip_norm, sip_terms, a_sip, b_sip, &du, &dv);
            float new_u = up - clamp(du, -200.0f, 200.0f);
            float new_v = vp - clamp(dv, -200.0f, 200.0f);
            float step = fmax(fabs(new_u - u), fabs(new_v - v));
            u = new_u;
            v = new_v;
            if (step < 1e-4f) break;
        }
        sx = u + crpix_x;
        sy = v + crpix_y;
    }

    if (!isfinite(sx) || !isfinite(sy) ||
        sx < 0.0f || sx > (float)(src_w - 1) ||
        sy < 0.0f || sy > (float)(src_h - 1)) {
        out_rgb[idx3] = 0.0f;
        out_rgb[idx3 + 1] = 0.0f;
        out_rgb[idx3 + 2] = 0.0f;
        out_feather[idx] = 0.0f;
        return;
    }

    int ix = (int)floor(sx);
    int iy = (int)floor(sy);
    float fx = sx - (float)ix;
    float fy = sy - (float)iy;

    // Bilinear feather lookup (w channel)
    int x1 = ix + 1;
    int y1 = iy + 1;
    float f00 = src_rgba[iy * src_w + ix].w;
    float f10 = (x1 < src_w) ? src_rgba[iy * src_w + x1].w : 0.0f;
    float f01 = (y1 < src_h) ? src_rgba[y1 * src_w + ix].w : 0.0f;
    float f11 = (x1 < src_w && y1 < src_h) ? src_rgba[y1 * src_w + x1].w : 0.0f;
    float feat = (1.0f - fy) * ((1.0f - fx) * f00 + fx * f10)
               + fy * ((1.0f - fx) * f01 + fx * f11);
    feat = clamp(feat, 0.0f, 1.0f);

    if (feat <= 1e-6f) {
        out_rgb[idx3] = 0.0f;
        out_rgb[idx3 + 1] = 0.0f;
        out_rgb[idx3 + 2] = 0.0f;
        out_feather[idx] = 0.0f;
        return;
    }

    // Separable Lanczos-4 weights (8x8 taps)
    float wx[8];
    float wy[8];
    float sum_wx = 0.0f;
    float sum_wy = 0.0f;
    for (int k = 0; k < 8; ++k) {
        float dk = (float)(k - 3);
        wx[k] = lanczos4_w(dk - fx);
        wy[k] = lanczos4_w(dk - fy);
        sum_wx += wx[k];
        sum_wy += wy[k];
    }
    float inv_sum_wx = (fabs(sum_wx) > 1e-6f) ? (1.0f / sum_wx) : 1.0f;
    float inv_sum_wy = (fabs(sum_wy) > 1e-6f) ? (1.0f / sum_wy) : 1.0f;
    for (int k = 0; k < 8; ++k) {
        wx[k] *= inv_sum_wx;
        wy[k] *= inv_sum_wy;
    }

    float3 acc = (float3)(0.0f, 0.0f, 0.0f);
    for (int j = 0; j < 8; ++j) {
        int yy = iy + j - 3;
        if (yy < 0 || yy >= src_h) continue;
        int row_off = yy * src_w;
        float3 row_acc = (float3)(0.0f, 0.0f, 0.0f);
        for (int i = 0; i < 8; ++i) {
            int xx = ix + i - 3;
            if (xx < 0 || xx >= src_w) continue;
            float4 px = src_rgba[row_off + xx];
            row_acc += wx[i] * px.xyz;
        }
        acc += wy[j] * row_acc;
    }

    acc = clamp(acc, 0.0f, 1.0f);
    out_rgb[idx3]     = acc.x;
    out_rgb[idx3 + 1] = acc.y;
    out_rgb[idx3 + 2] = acc.z;
    out_feather[idx]  = feat;

    // Mark non-empty (atomic_or avoids heavy contention compared to atomic_inc on every pixel)
    if (out_valid_count[0] == 0) {
        atomic_xchg(out_valid_count, 1);
    }
}

// Fused overlap-smart source-over compositing + optional linear-to-sRGB uint8 conversion
__kernel void composite_and_tonemap_chunk(
    __global float* comp_rgb,
    __global float* comp_cov,
    __global const float* warped_rgb,
    __global const float* warped_f,
    __global uchar* out_u8,
    const int n_pixels,
    const float opacity,
    const float shift_r,
    const float shift_g,
    const float shift_b,
    const float sky_lin_r,
    const float sky_lin_g,
    const float sky_lin_b,
    const uchar sky_u8_r,
    const uchar sky_u8_g,
    const uchar sky_u8_b,
    const int write_u8
) {
    int p = get_global_id(0);
    if (p >= n_pixels) return;
    int p3 = p * 3;

    float c_cov = clamp(comp_cov[p], 0.0f, 1.0f);
    float wf = clamp(warped_f[p], 0.0f, 1.0f);

    float cr = comp_rgb[p3];
    float cg = comp_rgb[p3 + 1];
    float cb = comp_rgb[p3 + 2];

    if (wf > 1e-6f) {
        float wr = clamp(warped_rgb[p3]     + shift_r, 0.0f, 1.0f);
        float wg = clamp(warped_rgb[p3 + 1] + shift_g, 0.0f, 1.0f);
        float wb = clamp(warped_rgb[p3 + 2] + shift_b, 0.0f, 1.0f);

        float prev_w = c_cov * (1.0f - wf * opacity);
        float new_w  = wf * (1.0f - c_cov * (1.0f - opacity));
        float out_c  = clamp(prev_w + new_w, 0.0f, 1.0f);

        if (out_c > 1e-6f) {
            float inv_c = 1.0f / out_c;
            cr = (cr * prev_w + wr * new_w) * inv_c;
            cg = (cg * prev_w + wg * new_w) * inv_c;
            cb = (cb * prev_w + wb * new_w) * inv_c;
        } else {
            cr = cg = cb = 0.0f;
        }
        c_cov = out_c;
        comp_rgb[p3]     = cr;
        comp_rgb[p3 + 1] = cg;
        comp_rgb[p3 + 2] = cb;
        comp_cov[p]      = c_cov;
    }

    if (write_u8 != 0) {
        if (c_cov <= 1e-5f) {
            out_u8[p3]     = sky_u8_r;
            out_u8[p3 + 1] = sky_u8_g;
            out_u8[p3 + 2] = sky_u8_b;
        } else {
            float inv = 1.0f - c_cov;
            float br = lin_to_srgb_scalar(cr * c_cov + sky_lin_r * inv);
            float bg = lin_to_srgb_scalar(cg * c_cov + sky_lin_g * inv);
            float bb = lin_to_srgb_scalar(cb * c_cov + sky_lin_b * inv);
            uchar ur = (uchar)clamp(br * 255.0f + 0.5f, 0.0f, 255.0f);
            uchar ug = (uchar)clamp(bg * 255.0f + 0.5f, 0.0f, 255.0f);
            uchar ub = (uchar)clamp(bb * 255.0f + 0.5f, 0.0f, 255.0f);
            out_u8[p3]     = (ur > sky_u8_r) ? ur : sky_u8_r;
            out_u8[p3 + 1] = (ug > sky_u8_g) ? ug : sky_u8_g;
            out_u8[p3 + 2] = (ub > sky_u8_b) ? ub : sky_u8_b;
        }
    }
}

// Standalone linear chunk -> calibrated sRGB uint8 (used by finalize_chunks)
__kernel void linear_chunk_to_u8(
    __global const float* comp_rgb,
    __global const float* comp_cov,
    __global uchar* out_u8,
    const int n_pixels,
    const float sky_lin_r,
    const float sky_lin_g,
    const float sky_lin_b,
    const uchar sky_u8_r,
    const uchar sky_u8_g,
    const uchar sky_u8_b
) {
    int p = get_global_id(0);
    if (p >= n_pixels) return;
    int p3 = p * 3;
    float cov = clamp(comp_cov[p], 0.0f, 1.0f);
    if (cov <= 1e-5f) {
        out_u8[p3]     = sky_u8_r;
        out_u8[p3 + 1] = sky_u8_g;
        out_u8[p3 + 2] = sky_u8_b;
        return;
    }
    float inv = 1.0f - cov;
    float br = lin_to_srgb_scalar(comp_rgb[p3]     * cov + sky_lin_r * inv);
    float bg = lin_to_srgb_scalar(comp_rgb[p3 + 1] * cov + sky_lin_g * inv);
    float bb = lin_to_srgb_scalar(comp_rgb[p3 + 2] * cov + sky_lin_b * inv);
    uchar ur = (uchar)clamp(br * 255.0f + 0.5f, 0.0f, 255.0f);
    uchar ug = (uchar)clamp(bg * 255.0f + 0.5f, 0.0f, 255.0f);
    uchar ub = (uchar)clamp(bb * 255.0f + 0.5f, 0.0f, 255.0f);
    out_u8[p3]     = (ur > sky_u8_r) ? ur : sky_u8_r;
    out_u8[p3 + 1] = (ug > sky_u8_g) ? ug : sky_u8_g;
    out_u8[p3 + 2] = (ub > sky_u8_b) ? ub : sky_u8_b;
}

// --- Star extraction GPU kernels (plate_solver.py) ---

__kernel void rgb_to_luma_resize(
    __global const float* img_rgb,
    __global float* out_gray,
    const int src_w,
    const int src_h,
    const int dst_w,
    const int dst_h
) {
    int x = get_global_id(0);
    int y = get_global_id(1);
    if (x >= dst_w || y >= dst_h) return;

    if (src_w == dst_w && src_h == dst_h) {
        int p3 = (y * src_w + x) * 3;
        out_gray[y * dst_w + x] =
            0.2126f * img_rgb[p3] + 0.7152f * img_rgb[p3 + 1] + 0.0722f * img_rgb[p3 + 2];
        return;
    }

    // Area-averaged box downscale matching cv2.INTER_AREA
    float x0f = (float)x * ((float)src_w / (float)dst_w);
    float x1f = (float)(x + 1) * ((float)src_w / (float)dst_w);
    float y0f = (float)y * ((float)src_h / (float)dst_h);
    float y1f = (float)(y + 1) * ((float)src_h / (float)dst_h);

    int ix0 = max(0, (int)floor(x0f));
    int ix1 = min(src_w, (int)ceil(x1f));
    int iy0 = max(0, (int)floor(y0f));
    int iy1 = min(src_h, (int)ceil(y1f));

    float acc = 0.0f;
    float wsum = 0.0f;
    for (int sy = iy0; sy < iy1; ++sy) {
        float wy = fmin((float)(sy + 1), y1f) - fmax((float)sy, y0f);
        if (wy <= 0.0f) continue;
        int row_off = sy * src_w;
        for (int sx = ix0; sx < ix1; ++sx) {
            float wx = fmin((float)(sx + 1), x1f) - fmax((float)sx, x0f);
            if (wx <= 0.0f) continue;
            float ww = wx * wy;
            int p3 = (row_off + sx) * 3;
            float lum = 0.2126f * img_rgb[p3] + 0.7152f * img_rgb[p3 + 1] + 0.0722f * img_rgb[p3 + 2];
            acc += lum * ww;
            wsum += ww;
        }
    }
    out_gray[y * dst_w + x] = (wsum > 0.0f) ? (acc / wsum) : 0.0f;
}

inline int reflect101(int i, int n) {
    if (n <= 1) return 0;
    while (i < 0 || i >= n) {
        if (i < 0) i = -i;
        if (i >= n) i = 2 * n - 2 - i;
    }
    return i;
}

__kernel void sep_conv_h(
    __global const float* src,
    __global float* dst,
    __global const float* weights,
    const int w,
    const int h,
    const int radius
) {
    int x = get_global_id(0);
    int y = get_global_id(1);
    if (x >= w || y >= h) return;

    int row = y * w;
    float acc = 0.0f;
    for (int k = -radius; k <= radius; ++k) {
        int xx = reflect101(x + k, w);
        acc += src[row + xx] * weights[k + radius];
    }
    dst[row + x] = acc;
}

__kernel void sep_conv_v(
    __global const float* src,
    __global float* dst,
    __global const float* weights,
    const int w,
    const int h,
    const int radius
) {
    int x = get_global_id(0);
    int y = get_global_id(1);
    if (x >= w || y >= h) return;

    float acc = 0.0f;
    for (int k = -radius; k <= radius; ++k) {
        int yy = reflect101(y + k, h);
        acc += src[yy * w + x] * weights[k + radius];
    }
    dst[y * w + x] = acc;
}

__kernel void sub_buffers(
    __global const float* a,
    __global const float* b,
    __global float* dst,
    const int n
) {
    int i = get_global_id(0);
    if (i >= n) return;
    dst[i] = a[i] - b[i];
}

__kernel void sobel3x3_hypot(
    __global const float* src,
    __global float* dst,
    const int w,
    const int h
) {
    int x = get_global_id(0);
    int y = get_global_id(1);
    if (x >= w || y >= h) return;

    int xm = reflect101(x - 1, w);
    int xp = reflect101(x + 1, w);
    int ym = reflect101(y - 1, h);
    int yp = reflect101(y + 1, h);

    float tl = src[ym * w + xm];
    float tc = src[ym * w + x];
    float tr = src[ym * w + xp];
    float ml = src[y  * w + xm];
    float mr = src[y  * w + xp];
    float bl = src[yp * w + xm];
    float bc = src[yp * w + x];
    float br = src[yp * w + xp];

    float gx = (tr + 2.0f * mr + br) - (tl + 2.0f * ml + bl);
    float gy = (bl + 2.0f * bc + br) - (tl + 2.0f * tc + tr);
    dst[y * w + x] = hypot(gx, gy);
}
"""


def _gaussian_1d_weights(sigma: float) -> Tuple[np.ndarray, int]:
    """Matches OpenCV getGaussianKernel size & weights for sigma > 0."""
    radius = max(1, int(round(sigma * 3.0)))
    xs = np.arange(-radius, radius + 1, dtype=np.float64)
    w = np.exp(-0.5 * (xs / sigma) ** 2)
    w /= np.sum(w)
    return w.astype(np.float32), radius


def _cpu_srgb_to_linear(arr: np.ndarray) -> np.ndarray:
    x = np.clip(arr.astype(np.float32), 0.0, 1.0)
    return np.where(x <= 0.04045, x / 12.92, np.power((x + 0.055) / 1.055, 2.4)).astype(np.float32)


def _cpu_linear_to_srgb(arr: np.ndarray) -> np.ndarray:
    x = np.clip(arr.astype(np.float32), 0.0, 1.0)
    return np.where(
        x <= 0.0031308,
        12.92 * x,
        1.055 * np.power(np.maximum(x, 1e-7), 1.0 / 2.4) - 0.055,
    ).astype(np.float32)


def _cpu_linear_to_chunk_u8(comp_rgb: np.ndarray, comp_cov: np.ndarray) -> np.ndarray:
    cov = np.clip(comp_cov.astype(np.float32), 0.0, 1.0)
    has_data = cov > 1e-5
    out = np.empty((comp_rgb.shape[0], comp_rgb.shape[1], 3), dtype=np.uint8)
    out[...] = SKY_BG_UINT8
    if not np.any(has_data):
        return out
    sky_bg_lin = _cpu_srgb_to_linear(SKY_BG_UINT8.astype(np.float32) / 255.0)
    blended_lin = comp_rgb * cov[..., None] + sky_bg_lin[None, None, :] * (1.0 - cov[..., None])
    srgb = _cpu_linear_to_srgb(blended_lin)
    rgb_u8 = np.clip(srgb * 255.0 + 0.5, 0, 255).astype(np.uint8)
    out[has_data] = np.maximum(rgb_u8[has_data], SKY_BG_UINT8)
    return out


class OpenCLRuntimeError(RuntimeError):
    """Raised when an OpenCL API call fails (triggers safe CPU fallback)."""


class _CLMem:
    """Typed wrapper around an OpenCL cl_mem handle so it is never confused with scalar int args."""

    __slots__ = ("ptr",)

    def __init__(self, raw_ptr: int) -> None:
        self.ptr = ctypes.c_void_p(raw_ptr)


class _OpenCLRuntime:
    """Zero-dependency ctypes OpenCL GPU runtime."""

    def __init__(self) -> None:
        self.lib: Any = None
        self.platform: Any = None
        self.device: Any = None
        self.context: Any = None
        self.queue: Any = None
        self.program: Any = None
        self.kernels: Dict[str, Any] = {}
        self.device_info: Dict[str, Any] = {}
        self.available_devices: List[Dict[str, Any]] = []
        self._lock = threading.RLock()
        self._load_and_init()

    @staticmethod
    def _load_library() -> Any:
        if sys.platform == "win32":
            return ctypes.WinDLL("OpenCL.dll")
        if sys.platform == "darwin":
            return ctypes.CDLL("/System/Library/Frameworks/OpenCL.framework/OpenCL")
        for lib_name in ("libOpenCL.so.1", "libOpenCL.so"):
            try:
                return ctypes.CDLL(lib_name)
            except OSError:
                continue
        raise OpenCLRuntimeError("Biblioteca OpenCL do sistema não encontrada.")

    def _bind_functions(self, cl: Any) -> None:
        vp = ctypes.c_void_p
        ui = ctypes.c_uint
        ci = ctypes.c_int
        sz = ctypes.c_size_t
        u64 = ctypes.c_uint64

        cl.clGetPlatformIDs.argtypes = [ui, ctypes.POINTER(vp), ctypes.POINTER(ui)]
        cl.clGetPlatformIDs.restype = ci

        cl.clGetPlatformInfo.argtypes = [vp, ui, sz, vp, ctypes.POINTER(sz)]
        cl.clGetPlatformInfo.restype = ci

        cl.clGetDeviceIDs.argtypes = [vp, u64, ui, ctypes.POINTER(vp), ctypes.POINTER(ui)]
        cl.clGetDeviceIDs.restype = ci

        cl.clGetDeviceInfo.argtypes = [vp, ui, sz, vp, ctypes.POINTER(sz)]
        cl.clGetDeviceInfo.restype = ci

        cl.clCreateContext.argtypes = [vp, ui, ctypes.POINTER(vp), vp, vp, ctypes.POINTER(ci)]
        cl.clCreateContext.restype = vp

        cl.clReleaseContext.argtypes = [vp]
        cl.clReleaseContext.restype = ci

        cl.clCreateCommandQueue.argtypes = [vp, vp, u64, ctypes.POINTER(ci)]
        cl.clCreateCommandQueue.restype = vp

        cl.clReleaseCommandQueue.argtypes = [vp]
        cl.clReleaseCommandQueue.restype = ci

        cl.clCreateProgramWithSource.argtypes = [
            vp, ui, ctypes.POINTER(ctypes.c_char_p), ctypes.POINTER(sz), ctypes.POINTER(ci)
        ]
        cl.clCreateProgramWithSource.restype = vp

        cl.clBuildProgram.argtypes = [vp, ui, ctypes.POINTER(vp), ctypes.c_char_p, vp, vp]
        cl.clBuildProgram.restype = ci

        cl.clGetProgramBuildInfo.argtypes = [vp, vp, ui, sz, vp, ctypes.POINTER(sz)]
        cl.clGetProgramBuildInfo.restype = ci

        cl.clReleaseProgram.argtypes = [vp]
        cl.clReleaseProgram.restype = ci

        cl.clCreateKernel.argtypes = [vp, ctypes.c_char_p, ctypes.POINTER(ci)]
        cl.clCreateKernel.restype = vp

        cl.clReleaseKernel.argtypes = [vp]
        cl.clReleaseKernel.restype = ci

        cl.clSetKernelArg.argtypes = [vp, ui, sz, vp]
        cl.clSetKernelArg.restype = ci

        cl.clCreateBuffer.argtypes = [vp, u64, sz, vp, ctypes.POINTER(ci)]
        cl.clCreateBuffer.restype = vp

        cl.clReleaseMemObject.argtypes = [vp]
        cl.clReleaseMemObject.restype = ci

        cl.clEnqueueNDRangeKernel.argtypes = [
            vp, vp, ui, ctypes.POINTER(sz), ctypes.POINTER(sz), ctypes.POINTER(sz), ui, vp, vp
        ]
        cl.clEnqueueNDRangeKernel.restype = ci

        cl.clEnqueueReadBuffer.argtypes = [vp, vp, ui, sz, sz, vp, ui, vp, vp]
        cl.clEnqueueReadBuffer.restype = ci

        cl.clEnqueueWriteBuffer.argtypes = [vp, vp, ui, sz, sz, vp, ui, vp, vp]
        cl.clEnqueueWriteBuffer.restype = ci

        cl.clFinish.argtypes = [vp]
        cl.clFinish.restype = ci

    def _get_str_info(self, fn: Any, obj: Any, param: int) -> str:
        size = ctypes.c_size_t(0)
        if fn(obj, param, 0, None, ctypes.byref(size)) != CL_SUCCESS or size.value == 0:
            return ""
        buf = ctypes.create_string_buffer(size.value)
        if fn(obj, param, size.value, buf, None) != CL_SUCCESS:
            return ""
        return buf.value.decode("utf-8", errors="replace").strip()

    def _load_and_init(self) -> None:
        cl = self._load_library()
        self._bind_functions(cl)
        self.lib = cl

        n_plats = ctypes.c_uint(0)
        err = cl.clGetPlatformIDs(0, None, ctypes.byref(n_plats))
        if err != CL_SUCCESS or n_plats.value == 0:
            raise OpenCLRuntimeError(f"Nenhuma plataforma OpenCL encontrada (err={err}).")

        plats = (ctypes.c_void_p * n_plats.value)()
        err = cl.clGetPlatformIDs(n_plats.value, plats, None)
        if err != CL_SUCCESS:
            raise OpenCLRuntimeError(f"clGetPlatformIDs falhou (err={err}).")

        device_filter = os.environ.get("ASTRO_OPENCL_DEVICE", "").strip().lower()
        candidates: List[Tuple[float, Any, Any, Dict[str, Any]]] = []

        for pi in range(n_plats.value):
            plat = plats[pi]
            plat_name = self._get_str_info(cl.clGetPlatformInfo, plat, CL_PLATFORM_NAME)
            plat_ver = self._get_str_info(cl.clGetPlatformInfo, plat, CL_PLATFORM_VERSION)
            n_devs = ctypes.c_uint(0)
            if cl.clGetDeviceIDs(plat, CL_DEVICE_TYPE_GPU, 0, None, ctypes.byref(n_devs)) != CL_SUCCESS or n_devs.value == 0:
                continue
            devs = (ctypes.c_void_p * n_devs.value)()
            if cl.clGetDeviceIDs(plat, CL_DEVICE_TYPE_GPU, n_devs.value, devs, None) != CL_SUCCESS:
                continue

            for di in range(n_devs.value):
                dev = devs[di]
                name = self._get_str_info(cl.clGetDeviceInfo, dev, CL_DEVICE_NAME)
                vendor = self._get_str_info(cl.clGetDeviceInfo, dev, CL_DEVICE_VENDOR)
                drv = self._get_str_info(cl.clGetDeviceInfo, dev, CL_DRIVER_VERSION)
                dev_ver = self._get_str_info(cl.clGetDeviceInfo, dev, CL_DEVICE_VERSION)
                cu = ctypes.c_uint(0)
                cl.clGetDeviceInfo(dev, CL_DEVICE_MAX_COMPUTE_UNITS, 4, ctypes.byref(cu), None)
                gmem = ctypes.c_uint64(0)
                cl.clGetDeviceInfo(dev, CL_DEVICE_GLOBAL_MEM_SIZE, 8, ctypes.byref(gmem), None)
                malloc = ctypes.c_uint64(0)
                cl.clGetDeviceInfo(dev, CL_DEVICE_MAX_MEM_ALLOC_SIZE, 8, ctypes.byref(malloc), None)
                mwg = ctypes.c_size_t(0)
                cl.clGetDeviceInfo(dev, CL_DEVICE_MAX_WORK_GROUP_SIZE, ctypes.sizeof(mwg), ctypes.byref(mwg), None)

                info = {
                    "id": len(self.available_devices),
                    "name": name or "GPU OpenCL",
                    "vendor": vendor or plat_name or "OpenCL",
                    "platform_name": plat_name,
                    "opencl_version": dev_ver or plat_ver,
                    "driver_version": drv,
                    "compute_units": int(cu.value),
                    "global_mem_mb": int(gmem.value // (1024 * 1024)),
                    "max_alloc_bytes": int(malloc.value),
                    "max_alloc_mb": int(malloc.value // (1024 * 1024)),
                    "max_work_group_size": int(mwg.value),
                    "backend": "opencl",
                }
                self.available_devices.append(info)

                # Prefer discrete GPUs / larger VRAM / higher CU count, and honor optional device filter
                score = float(info["global_mem_mb"]) + float(info["compute_units"]) * 128.0
                vlow = (vendor + " " + name).lower()
                if "nvidia" in vlow or "amd" in vlow or "radeon" in vlow:
                    score += 4000.0
                if "microsoft basic" in vlow or "llvmpipe" in vlow or "warp" in vlow:
                    score -= 100000.0
                if device_filter and device_filter in vlow:
                    score += 1000000.0
                candidates.append((score, plat, dev, info))

        if not candidates:
            raise OpenCLRuntimeError("Nenhuma GPU compatível com OpenCL encontrada.")

        candidates.sort(key=lambda item: item[0], reverse=True)
        _, self.platform, self.device, self.device_info = candidates[0]

        err = ctypes.c_int(0)
        dev_arr = (ctypes.c_void_p * 1)(self.device)
        self.context = cl.clCreateContext(None, 1, dev_arr, None, None, ctypes.byref(err))
        if err.value != CL_SUCCESS or not self.context:
            raise OpenCLRuntimeError(f"clCreateContext falhou (err={err.value}).")

        self.queue = cl.clCreateCommandQueue(self.context, self.device, 0, ctypes.byref(err))
        if err.value != CL_SUCCESS or not self.queue:
            raise OpenCLRuntimeError(f"clCreateCommandQueue falhou (err={err.value}).")

        src_bytes = _OPENCL_KERNEL_SOURCE.encode("utf-8")
        src_ptr = ctypes.c_char_p(src_bytes)
        src_len = ctypes.c_size_t(len(src_bytes))
        self.program = cl.clCreateProgramWithSource(
            self.context, 1, ctypes.byref(src_ptr), ctypes.byref(src_len), ctypes.byref(err)
        )
        if err.value != CL_SUCCESS or not self.program:
            raise OpenCLRuntimeError(f"clCreateProgramWithSource falhou (err={err.value}).")

        b_err = cl.clBuildProgram(self.program, 1, dev_arr, b"", None, None)
        if b_err != CL_SUCCESS:
            log_size = ctypes.c_size_t(0)
            cl.clGetProgramBuildInfo(self.program, self.device, CL_PROGRAM_BUILD_LOG, 0, None, ctypes.byref(log_size))
            build_log = ""
            if log_size.value > 0:
                lbuf = ctypes.create_string_buffer(log_size.value)
                cl.clGetProgramBuildInfo(self.program, self.device, CL_PROGRAM_BUILD_LOG, log_size.value, lbuf, None)
                build_log = lbuf.value.decode("utf-8", errors="replace").strip()
            raise OpenCLRuntimeError(f"Falha ao compilar kernels OpenCL (err={b_err}): {build_log[:500]}")

        kernel_names = (
            "srgb_to_linear_buf",
            "linear_to_srgb_buf",
            "bg_subtract_and_luma",
            "asinh_stretch_to_linear",
            "prepare_srgb_capture",
            "wcs_world_to_pixel_grid_kernel",
            "wcs_project_lanczos4_chunk",
            "composite_and_tonemap_chunk",
            "linear_chunk_to_u8",
            "rgb_to_luma_resize",
            "sep_conv_h",
            "sep_conv_v",
            "sub_buffers",
            "sobel3x3_hypot",
        )
        for kname in kernel_names:
            k = cl.clCreateKernel(self.program, kname.encode("ascii"), ctypes.byref(err))
            if err.value != CL_SUCCESS or not k:
                raise OpenCLRuntimeError(f"clCreateKernel('{kname}') falhou (err={err.value}).")
            self.kernels[kname] = k

    def close(self) -> None:
        with self._lock:
            cl = self.lib
            if cl is None:
                return
            for k in self.kernels.values():
                try:
                    cl.clReleaseKernel(k)
                except Exception:
                    pass
            self.kernels.clear()
            if self.program:
                try:
                    cl.clReleaseProgram(self.program)
                except Exception:
                    pass
                self.program = None
            if self.queue:
                try:
                    cl.clReleaseCommandQueue(self.queue)
                except Exception:
                    pass
                self.queue = None
            if self.context:
                try:
                    cl.clReleaseContext(self.context)
                except Exception:
                    pass
                self.context = None

    def _check_alloc_size(self, nbytes: int) -> None:
        max_alloc = int(self.device_info.get("max_alloc_bytes", 0))
        if max_alloc > 0 and nbytes > int(max_alloc * 0.85):
            raise OpenCLRuntimeError(
                f"Buffer ({nbytes // (1024 * 1024)} MB) excede limite da GPU ({max_alloc // (1024 * 1024)} MB)."
            )

    def create_buffer_from_array(self, arr: np.ndarray, flags: int = CL_MEM_READ_ONLY) -> _CLMem:
        c_arr = np.ascontiguousarray(arr)
        nbytes = max(4, int(c_arr.nbytes))
        self._check_alloc_size(nbytes)
        err = ctypes.c_int(0)
        buf = self.lib.clCreateBuffer(
            self.context, flags | CL_MEM_COPY_HOST_PTR, nbytes, ctypes.c_void_p(c_arr.ctypes.data), ctypes.byref(err)
        )
        if err.value != CL_SUCCESS or not buf:
            raise OpenCLRuntimeError(f"clCreateBuffer(copy, {nbytes}B) falhou (err={err.value}).")
        return _CLMem(buf)

    def create_empty_buffer(self, nbytes: int, flags: int = CL_MEM_WRITE_ONLY) -> _CLMem:
        nbytes = max(4, int(nbytes))
        self._check_alloc_size(nbytes)
        err = ctypes.c_int(0)
        buf = self.lib.clCreateBuffer(self.context, flags, nbytes, None, ctypes.byref(err))
        if err.value != CL_SUCCESS or not buf:
            raise OpenCLRuntimeError(f"clCreateBuffer(empty, {nbytes}B) falhou (err={err.value}).")
        return _CLMem(buf)

    def release_buffer(self, buf: Optional[_CLMem]) -> None:
        if buf is not None and buf.ptr.value:
            try:
                self.lib.clReleaseMemObject(buf.ptr)
            except Exception:
                pass
            buf.ptr = ctypes.c_void_p(0)

    def _set_args(self, kernel: Any, args: List[Any]) -> None:
        cl = self.lib
        for idx, arg in enumerate(args):
            if isinstance(arg, _CLMem):
                cval: Any = arg.ptr
            elif isinstance(arg, ctypes._SimpleCData):
                cval = arg
            elif isinstance(arg, int):
                cval = ctypes.c_int(arg)
            elif isinstance(arg, float):
                cval = ctypes.c_float(arg)
            else:
                cval = ctypes.c_void_p(arg)
            err = cl.clSetKernelArg(kernel, idx, ctypes.sizeof(cval), ctypes.byref(cval))
            if err != CL_SUCCESS:
                raise OpenCLRuntimeError(f"clSetKernelArg(idx={idx}) falhou (err={err}).")

    def enqueue_1d(self, kernel_name: str, global_n: int, args: List[Any], local_n: int = 128) -> None:
        kernel = self.kernels[kernel_name]
        self._set_args(kernel, args)
        padded = ((global_n + local_n - 1) // local_n) * local_n
        gsize = (ctypes.c_size_t * 1)(padded)
        lsize = (ctypes.c_size_t * 1)(local_n)
        err = self.lib.clEnqueueNDRangeKernel(self.queue, kernel, 1, None, gsize, lsize, 0, None, None)
        if err != CL_SUCCESS:
            # Retry letting OpenCL pick work-group size
            g_exact = (ctypes.c_size_t * 1)(global_n)
            err = self.lib.clEnqueueNDRangeKernel(self.queue, kernel, 1, None, g_exact, None, 0, None, None)
            if err != CL_SUCCESS:
                raise OpenCLRuntimeError(f"clEnqueueNDRangeKernel('{kernel_name}', 1D) falhou (err={err}).")

    def enqueue_2d(
        self, kernel_name: str, width: int, height: int, args: List[Any], local_xy: Tuple[int, int] = (16, 16)
    ) -> None:
        kernel = self.kernels[kernel_name]
        self._set_args(kernel, args)
        lx, ly = local_xy
        gw = ((width + lx - 1) // lx) * lx
        gh = ((height + ly - 1) // ly) * ly
        gsize = (ctypes.c_size_t * 2)(gw, gh)
        lsize = (ctypes.c_size_t * 2)(lx, ly)
        err = self.lib.clEnqueueNDRangeKernel(self.queue, kernel, 2, None, gsize, lsize, 0, None, None)
        if err != CL_SUCCESS:
            g_exact = (ctypes.c_size_t * 2)(width, height)
            err = self.lib.clEnqueueNDRangeKernel(self.queue, kernel, 2, None, g_exact, None, 0, None, None)
            if err != CL_SUCCESS:
                raise OpenCLRuntimeError(f"clEnqueueNDRangeKernel('{kernel_name}', 2D) falhou (err={err}).")

    def read_buffer(self, buf: _CLMem, dst_arr: np.ndarray) -> np.ndarray:
        err = self.lib.clEnqueueReadBuffer(
            self.queue, buf.ptr, CL_TRUE, 0, dst_arr.nbytes, ctypes.c_void_p(dst_arr.ctypes.data), 0, None, None
        )
        if err != CL_SUCCESS:
            raise OpenCLRuntimeError(f"clEnqueueReadBuffer falhou (err={err}).")
        return dst_arr

    def write_buffer(self, buf: _CLMem, src_arr: np.ndarray) -> None:
        c_arr = np.ascontiguousarray(src_arr)
        err = self.lib.clEnqueueWriteBuffer(
            self.queue, buf.ptr, CL_TRUE, 0, c_arr.nbytes, ctypes.c_void_p(c_arr.ctypes.data), 0, None, None
        )
        if err != CL_SUCCESS:
            raise OpenCLRuntimeError(f"clEnqueueWriteBuffer falhou (err={err}).")


class CaptureGpuSession:
    """
    Holds a capture's packed RGBA (lin_rgb + feather) resident in GPU memory across all chunks,
    eliminating repeated host->device transfers. Automatically falls back to CPU per-chunk if
    GPU is unavailable, disabled, or encounters a runtime error.
    """

    def __init__(
        self,
        accel: "HardwareAccelerator",
        lin_rgb: np.ndarray,
        feather: np.ndarray,
    ) -> None:
        self.accel = accel
        self.lin_rgb = np.ascontiguousarray(lin_rgb, dtype=np.float32)
        self.feather = np.ascontiguousarray(feather, dtype=np.float32)
        self.src_h, self.src_w = self.lin_rgb.shape[:2]
        self._src_rgba_buf: Any = None
        self._active_gpu = False

    def __enter__(self) -> "CaptureGpuSession":
        rt = self.accel._get_active_opencl()
        if rt is not None:
            try:
                rgba = np.empty((self.src_h, self.src_w, 4), dtype=np.float32)
                rgba[..., :3] = self.lin_rgb
                rgba[..., 3] = self.feather
                with rt._lock:
                    self._src_rgba_buf = rt.create_buffer_from_array(rgba, CL_MEM_READ_ONLY)
                self._active_gpu = True
            except Exception as exc:
                self.accel._record_runtime_fallback("capture_session_upload", exc)
                self._active_gpu = False
                self._src_rgba_buf = None
        return self

    def __exit__(self, exc_type: Any, exc_val: Any, exc_tb: Any) -> None:
        if self._src_rgba_buf is not None:
            rt = self.accel._cl
            if rt is not None:
                with rt._lock:
                    rt.release_buffer(self._src_rgba_buf)
            self._src_rgba_buf = None
        self._active_gpu = False

    def project_and_remap_chunk(
        self,
        wcs: Any,
        ra_1d: np.ndarray,
        dec_1d: np.ndarray,
    ) -> Optional[Tuple[np.ndarray, np.ndarray]]:
        """
        Projects an equirectangular chunk grid through TAN-SIP WCS and remaps
        both lin_rgb (Lanczos4) and feather (Bilinear).
        Returns (warped_rgb_f32, warped_feather_f32) or None if no pixels fall inside.
        """
        cs = len(ra_1d)
        rt = self.accel._get_active_opencl() if self._active_gpu and self._src_rgba_buf is not None else None

        if rt is not None:
            try:
                res = self._gpu_project_and_remap(rt, wcs, ra_1d, dec_1d, cs)
                self.accel._record_gpu_op()
                return res
            except Exception as exc:
                self.accel._record_runtime_fallback("wcs_project_lanczos4_chunk", exc)
                # Disable GPU upload session if runtime failed fatally
                if not self.accel.using_gpu:
                    self._active_gpu = False

        # CPU fallback
        return self._cpu_project_and_remap(wcs, ra_1d, dec_1d)

    def _gpu_project_and_remap(
        self,
        rt: _OpenCLRuntime,
        wcs: Any,
        ra_1d: np.ndarray,
        dec_1d: np.ndarray,
        cs: int,
    ) -> Optional[Tuple[np.ndarray, np.ndarray]]:
        # Precompute 1D trig vectors in float64 on CPU (~0.01ms) for exact RA/Dec precision
        ra_rad = np.deg2rad(np.asarray(ra_1d, dtype=np.float64))
        dec_rad = np.deg2rad(np.asarray(dec_1d, dtype=np.float64))
        ra0 = math.radians(wcs.crval_ra)
        dec0 = math.radians(wcs.crval_dec)
        sin_d0 = float(math.sin(dec0))
        cos_d0 = float(math.cos(dec0))

        sin_d = np.sin(dec_rad).astype(np.float32)
        cos_d = np.cos(dec_rad).astype(np.float32)
        dra = ra_rad - ra0
        sin_dra = np.sin(dra).astype(np.float32)
        cos_dra = np.cos(dra).astype(np.float32)

        a_sip_arr = np.zeros(8, dtype=np.float32)
        b_sip_arr = np.zeros(8, dtype=np.float32)
        sip_terms = 0
        if wcs.a_sip is not None and wcs.b_sip is not None:
            sip_terms = min(7, len(wcs.a_sip), len(wcs.b_sip))
            a_sip_arr[:sip_terms] = wcs.a_sip[:sip_terms].astype(np.float32)
            b_sip_arr[:sip_terms] = wcs.b_sip[:sip_terms].astype(np.float32)

        inv_sip_norm = 1.0 / float(wcs.sip_norm if wcs.sip_norm > 0.0 else 1.0)
        sip_pad = 0.15 * float(max(wcs.image_width, wcs.image_height))
        valid_flag = np.zeros(1, dtype=np.int32)

        bufs: List[Any] = []
        with rt._lock:
            try:
                b_sd = rt.create_buffer_from_array(sin_d, CL_MEM_READ_ONLY); bufs.append(b_sd)
                b_cd = rt.create_buffer_from_array(cos_d, CL_MEM_READ_ONLY); bufs.append(b_cd)
                b_sra = rt.create_buffer_from_array(sin_dra, CL_MEM_READ_ONLY); bufs.append(b_sra)
                b_cra = rt.create_buffer_from_array(cos_dra, CL_MEM_READ_ONLY); bufs.append(b_cra)
                b_asip = rt.create_buffer_from_array(a_sip_arr, CL_MEM_READ_ONLY); bufs.append(b_asip)
                b_bsip = rt.create_buffer_from_array(b_sip_arr, CL_MEM_READ_ONLY); bufs.append(b_bsip)
                b_rgb = rt.create_empty_buffer(cs * cs * 3 * 4, CL_MEM_WRITE_ONLY); bufs.append(b_rgb)
                b_feat = rt.create_empty_buffer(cs * cs * 4, CL_MEM_WRITE_ONLY); bufs.append(b_feat)
                b_cnt = rt.create_buffer_from_array(valid_flag, CL_MEM_READ_WRITE); bufs.append(b_cnt)

                rt.enqueue_2d(
                    "wcs_project_lanczos4_chunk",
                    cs, cs,
                    [
                        self._src_rgba_buf,
                        b_sd, b_cd, b_sra, b_cra,
                        b_asip, b_bsip,
                        b_rgb, b_feat, b_cnt,
                        int(cs), int(self.src_w), int(self.src_h),
                        float(sin_d0), float(cos_d0),
                        float(wcs.cd_inv[0, 0]), float(wcs.cd_inv[0, 1]),
                        float(wcs.cd_inv[1, 0]), float(wcs.cd_inv[1, 1]),
                        float(wcs.crpix_x), float(wcs.crpix_y),
                        float(inv_sip_norm), int(sip_terms), float(sip_pad),
                    ],
                )

                # Read 4-byte flag first to skip empty chunks without transferring 16 MB
                rt.read_buffer(b_cnt, valid_flag)
                if int(valid_flag[0]) == 0:
                    return None

                warped_rgb = np.empty((cs, cs, 3), dtype=np.float32)
                warped_f = np.empty((cs, cs), dtype=np.float32)
                rt.read_buffer(b_rgb, warped_rgb)
                rt.read_buffer(b_feat, warped_f)
                return warped_rgb, warped_f
            finally:
                for b in bufs:
                    rt.release_buffer(b)

    def _cpu_project_and_remap(
        self,
        wcs: Any,
        ra_1d: np.ndarray,
        dec_1d: np.ndarray,
    ) -> Optional[Tuple[np.ndarray, np.ndarray]]:
        src_x, src_y = wcs.world_to_pixel_grid(ra_1d, dec_1d)
        inside = (
            np.isfinite(src_x)
            & np.isfinite(src_y)
            & (src_x >= 0.0) & (src_x <= wcs.image_width - 1.0)
            & (src_y >= 0.0) & (src_y <= wcs.image_height - 1.0)
        )
        if not np.any(inside):
            return None

        map_x = np.where(inside, src_x, -10.0).astype(np.float32)
        map_y = np.where(inside, src_y, -10.0).astype(np.float32)

        warped_rgb = cv2.remap(
            self.lin_rgb, map_x, map_y,
            interpolation=cv2.INTER_LANCZOS4,
            borderMode=cv2.BORDER_CONSTANT,
            borderValue=(0.0, 0.0, 0.0),
        )
        warped_rgb = np.clip(warped_rgb, 0.0, 1.0).astype(np.float32)

        warped_f = cv2.remap(
            self.feather, map_x, map_y,
            interpolation=cv2.INTER_LINEAR,
            borderMode=cv2.BORDER_CONSTANT,
            borderValue=0.0,
        )
        warped_f = np.where(inside, np.clip(warped_f, 0.0, 1.0), 0.0).astype(np.float32)
        if float(np.max(warped_f)) <= 1e-6:
            return None
        return warped_rgb, warped_f


class HardwareAccelerator:
    """
    Central hardware acceleration controller with automatic GPU discovery,
    runtime error recovery, and seamless CPU fallback.
    """

    def __init__(self) -> None:
        self._lock = threading.RLock()
        self._cl: Optional[_OpenCLRuntime] = None
        self._cl_init_attempted = False
        self._cl_init_error: Optional[str] = None
        self._consecutive_failures = 0
        self._gpu_disabled_by_error = False

        self.requested_mode: str = self._load_initial_mode()
        self.gpu_ops_count: int = 0
        self.cpu_fallback_ops_count: int = 0
        self.last_fallback_reason: Optional[str] = None
        self.cpu_threads: int = max(1, os.cpu_count() or 4)
        self._cpu_label: str = f"CPU ({platform.machine() or 'generic'}, {self.cpu_threads} threads)"

        if self.requested_mode in ("auto", "gpu"):
            self._ensure_opencl_initialized()

    @staticmethod
    def _config_path() -> Path:
        return config.DATA_DIR / "hardware_config.json"

    def _load_initial_mode(self) -> str:
        env_mode = os.environ.get("ASTRO_ACCEL_MODE", "").strip().lower()
        if env_mode in VALID_MODES:
            return env_mode
        cfg_path = self._config_path()
        if cfg_path.exists():
            try:
                data = json.loads(cfg_path.read_text(encoding="utf-8"))
                m = str(data.get("mode", "auto")).strip().lower()
                if m in VALID_MODES:
                    return m
            except Exception:
                pass
        return "auto"

    def _save_mode(self, mode: str) -> None:
        try:
            cfg_path = self._config_path()
            cfg_path.parent.mkdir(parents=True, exist_ok=True)
            cfg_path.write_text(json.dumps({"mode": mode}, indent=2), encoding="utf-8")
        except Exception:
            pass

    def _ensure_opencl_initialized(self) -> None:
        with self._lock:
            if self._cl_init_attempted:
                return
            self._cl_init_attempted = True
            try:
                self._cl = _OpenCLRuntime()
                self._cl_init_error = None
                self._gpu_disabled_by_error = False
                self._consecutive_failures = 0
                info = self._cl.device_info
                print(
                    f"[HwAccel] GPU OpenCL ativa: {info.get('name')} "
                    f"({info.get('compute_units')} CUs, {info.get('global_mem_mb')} MB, {info.get('opencl_version')})"
                )
            except Exception as exc:
                self._cl = None
                self._cl_init_error = str(exc)
                self.last_fallback_reason = str(exc)
                print(f"[HwAccel] GPU OpenCL indisponível ({exc}); operando em fallback CPU ({self._cpu_label}).")

    def _get_active_opencl(self) -> Optional[_OpenCLRuntime]:
        if self.requested_mode == "cpu" or self._gpu_disabled_by_error:
            return None
        if not self._cl_init_attempted:
            self._ensure_opencl_initialized()
        return self._cl

    @property
    def using_gpu(self) -> bool:
        return self._get_active_opencl() is not None

    @property
    def gpu_available(self) -> bool:
        if not self._cl_init_attempted:
            self._ensure_opencl_initialized()
        return self._cl is not None and not self._gpu_disabled_by_error

    def _record_gpu_op(self) -> None:
        self.gpu_ops_count += 1
        self._consecutive_failures = 0

    def _record_runtime_fallback(self, op_name: str, exc: Exception) -> None:
        with self._lock:
            self.cpu_fallback_ops_count += 1
            self._consecutive_failures += 1
            msg = f"Fallback CPU em '{op_name}': {exc}"
            self.last_fallback_reason = msg
            print(f"[HwAccel] {msg}")
            if self._consecutive_failures >= 3:
                print("[HwAccel] Falhas repetidas de GPU detectadas — desativando GPU até reinício/reativação manual.")
                self._gpu_disabled_by_error = True

    def set_mode(self, mode: str) -> Dict[str, Any]:
        norm = str(mode or "auto").strip().lower()
        if norm not in VALID_MODES:
            raise ValueError(f"Modo inválido: '{mode}'. Use: {', '.join(VALID_MODES)}")

        with self._lock:
            self.requested_mode = norm
            self._save_mode(norm)
            if norm in ("auto", "gpu"):
                # Allow re-probing if user explicitly re-enables GPU after a previous failure
                if self._gpu_disabled_by_error or (self._cl is None and norm == "gpu"):
                    if self._cl is not None:
                        self._cl.close()
                        self._cl = None
                    self._cl_init_attempted = False
                    self._gpu_disabled_by_error = False
                    self._consecutive_failures = 0
                self._ensure_opencl_initialized()
            elif norm == "cpu":
                self.last_fallback_reason = None

        return self.get_status()

    def get_status(self) -> Dict[str, Any]:
        with self._lock:
            # Probe lazily once so UI knows whether a GPU is physically available even in CPU mode
            if not self._cl_init_attempted:
                self._ensure_opencl_initialized()

            active_cl = self._get_active_opencl()
            using_gpu = active_cl is not None
            gpu_avail = self._cl is not None and not self._gpu_disabled_by_error

            fallback_active = (self.requested_mode in ("auto", "gpu")) and not using_gpu
            fallback_reason = None
            if fallback_active:
                fallback_reason = self.last_fallback_reason or self._cl_init_error or "Nenhuma GPU OpenCL disponível."
            elif self.cpu_fallback_ops_count > 0 and self.last_fallback_reason:
                fallback_reason = self.last_fallback_reason

            if using_gpu and active_cl is not None:
                info = active_cl.device_info
                return {
                    "requested_mode": self.requested_mode,
                    "active_backend": "opencl",
                    "using_gpu": True,
                    "gpu_available": True,
                    "device_name": info.get("name", "GPU OpenCL"),
                    "device_vendor": info.get("vendor", "OpenCL"),
                    "driver_version": info.get("driver_version", ""),
                    "opencl_version": info.get("opencl_version", ""),
                    "compute_units": info.get("compute_units", 0),
                    "global_mem_mb": info.get("global_mem_mb", 0),
                    "max_alloc_mb": info.get("max_alloc_mb", 0),
                    "cpu_threads": self.cpu_threads,
                    "fallback_active": False,
                    "fallback_reason": fallback_reason,
                    "gpu_ops_count": self.gpu_ops_count,
                    "cpu_fallback_ops_count": self.cpu_fallback_ops_count,
                    "available_devices": list(active_cl.available_devices),
                }

            avail_devs = list(self._cl.available_devices) if self._cl is not None else []
            return {
                "requested_mode": self.requested_mode,
                "active_backend": "cpu",
                "using_gpu": False,
                "gpu_available": gpu_avail,
                "device_name": self._cpu_label,
                "device_vendor": "CPU",
                "driver_version": "",
                "opencl_version": "",
                "compute_units": self.cpu_threads,
                "global_mem_mb": 0,
                "max_alloc_mb": 0,
                "cpu_threads": self.cpu_threads,
                "fallback_active": fallback_active,
                "fallback_reason": fallback_reason,
                "gpu_ops_count": self.gpu_ops_count,
                "cpu_fallback_ops_count": self.cpu_fallback_ops_count,
                "available_devices": avail_devs,
            }

    # -----------------------------------------------------------------------
    # Accelerated Operations (each with automatic CPU fallback)
    # -----------------------------------------------------------------------

    def capture_session(self, lin_rgb: np.ndarray, feather: np.ndarray) -> CaptureGpuSession:
        return CaptureGpuSession(self, lin_rgb, feather)

    def srgb_to_linear(self, arr: np.ndarray) -> np.ndarray:
        rt = self._get_active_opencl()
        if rt is not None and arr.size >= 65536:
            try:
                src = np.ascontiguousarray(arr, dtype=np.float32)
                dst = np.empty_like(src)
                with rt._lock:
                    b_in = rt.create_buffer_from_array(src, CL_MEM_READ_ONLY)
                    b_out = rt.create_empty_buffer(src.nbytes, CL_MEM_WRITE_ONLY)
                    try:
                        rt.enqueue_1d("srgb_to_linear_buf", int(src.size), [b_in, b_out, int(src.size)])
                        rt.read_buffer(b_out, dst)
                    finally:
                        rt.release_buffer(b_in)
                        rt.release_buffer(b_out)
                self._record_gpu_op()
                return dst
            except Exception as exc:
                self._record_runtime_fallback("srgb_to_linear", exc)
        return _cpu_srgb_to_linear(arr)

    def linear_to_srgb(self, arr: np.ndarray) -> np.ndarray:
        rt = self._get_active_opencl()
        if rt is not None and arr.size >= 65536:
            try:
                src = np.ascontiguousarray(arr, dtype=np.float32)
                dst = np.empty_like(src)
                with rt._lock:
                    b_in = rt.create_buffer_from_array(src, CL_MEM_READ_ONLY)
                    b_out = rt.create_empty_buffer(src.nbytes, CL_MEM_WRITE_ONLY)
                    try:
                        rt.enqueue_1d("linear_to_srgb_buf", int(src.size), [b_in, b_out, int(src.size)])
                        rt.read_buffer(b_out, dst)
                    finally:
                        rt.release_buffer(b_in)
                        rt.release_buffer(b_out)
                self._record_gpu_op()
                return dst
            except Exception as exc:
                self._record_runtime_fallback("linear_to_srgb", exc)
        return _cpu_linear_to_srgb(arr)

    def prepare_linear_capture(
        self,
        image_rgb: np.ndarray,
        bg_small_rgb: np.ndarray,
        sky_pedestal: float = 0.024,
        beta: float = 10.0,
    ) -> Optional[Tuple[np.ndarray, np.ndarray]]:
        """
        GPU-accelerated linear science image preparation:
          1. Bilinearly upsamples bg_small_rgb & subtracts sky glow + computes Rec.709 lum & valid mask.
          2. Computes robust median/MAD/99.95% on subsampled lum & clean on CPU (<2 ms).
          3. Runs fused Asinh stretch + sRGB-to-linear + mask in VRAM.
        Returns None to signal caller to execute CPU fallback.
        """
        rt = self._get_active_opencl()
        if rt is None or image_rgb.shape[0] * image_rgb.shape[1] < 32768:
            return None

        h, w = image_rgb.shape[:2]
        sh, sw = bg_small_rgb.shape[:2]
        n_px = h * w
        ds_w = (w + 3) // 4
        ds_h = (h + 3) // 4
        ds_n = ds_w * ds_h
        bufs: List[Any] = []
        try:
            img_f32 = np.ascontiguousarray(image_rgb, dtype=np.float32)
            bg_f32 = np.ascontiguousarray(bg_small_rgb, dtype=np.float32)
            lum_ds = np.empty((ds_h, ds_w), dtype=np.float32)
            sub_ds = np.empty((ds_h, ds_w, 3), dtype=np.float32)
            lin_out = np.empty((h, w, 3), dtype=np.float32)
            valid_out = np.empty((h, w), dtype=np.uint8)

            with rt._lock:
                try:
                    b_img = rt.create_buffer_from_array(img_f32, CL_MEM_READ_ONLY); bufs.append(b_img)
                    b_bg = rt.create_buffer_from_array(bg_f32, CL_MEM_READ_ONLY); bufs.append(b_bg)
                    b_sub = rt.create_empty_buffer(img_f32.nbytes, CL_MEM_READ_WRITE); bufs.append(b_sub)
                    b_lum_ds = rt.create_empty_buffer(ds_n * 4, CL_MEM_WRITE_ONLY); bufs.append(b_lum_ds)
                    b_sub_ds = rt.create_empty_buffer(ds_n * 3 * 4, CL_MEM_WRITE_ONLY); bufs.append(b_sub_ds)
                    b_val = rt.create_empty_buffer(n_px, CL_MEM_READ_WRITE); bufs.append(b_val)
                    b_out = rt.create_empty_buffer(img_f32.nbytes, CL_MEM_WRITE_ONLY); bufs.append(b_out)

                    rt.enqueue_2d(
                        "bg_subtract_and_luma",
                        w, h,
                        [b_img, b_bg, b_sub, b_lum_ds, b_sub_ds, b_val, int(w), int(h), int(sw), int(sh), int(ds_w)],
                    )
                    rt.read_buffer(b_lum_ds, lum_ds)
                    rt.read_buffer(b_sub_ds, sub_ds)

                    med = float(np.median(lum_ds))
                    mad = float(np.median(np.abs(lum_ds - med)))
                    sigma = max(1.4826 * mad, 1e-5)
                    floor_val = med + 2.0 * sigma

                    clean_sample = np.maximum(0.0, sub_ds - floor_val)
                    hi = max(float(np.percentile(clean_sample, 99.95)), 0.08)

                    rt.enqueue_1d(
                        "asinh_stretch_to_linear",
                        n_px,
                        [
                            b_sub, b_val, b_out,
                            int(n_px),
                            float(floor_val),
                            float(1.0 / hi),
                            float(beta),
                            float(1.0 / math.asinh(beta)),
                            float(sky_pedestal),
                        ],
                    )
                    rt.read_buffer(b_out, lin_out)
                    rt.read_buffer(b_val, valid_out)
                finally:
                    for b in bufs:
                        rt.release_buffer(b)

            self._record_gpu_op()
            return lin_out, valid_out
        except Exception as exc:
            self._record_runtime_fallback("prepare_linear_capture", exc)
            return None

    def prepare_srgb_capture(
        self,
        image_rgb: np.ndarray,
        bg_small_rgb: Optional[np.ndarray],
    ) -> Optional[Tuple[np.ndarray, np.ndarray]]:
        """GPU-accelerated sRGB capture preparation (optional haze removal + sRGB->linear + mask)."""
        rt = self._get_active_opencl()
        if rt is None or image_rgb.shape[0] * image_rgb.shape[1] < 32768:
            return None

        h, w = image_rgb.shape[:2]
        apply_haze = 1 if bg_small_rgb is not None else 0
        bg_arr = (
            np.ascontiguousarray(bg_small_rgb, dtype=np.float32)
            if bg_small_rgb is not None
            else np.zeros((1, 1, 3), dtype=np.float32)
        )
        sh, sw = bg_arr.shape[:2]
        bufs: List[Any] = []
        try:
            img_f32 = np.ascontiguousarray(image_rgb, dtype=np.float32)
            lin_out = np.empty((h, w, 3), dtype=np.float32)
            valid_out = np.empty((h, w), dtype=np.uint8)
            with rt._lock:
                try:
                    b_img = rt.create_buffer_from_array(img_f32, CL_MEM_READ_ONLY); bufs.append(b_img)
                    b_bg = rt.create_buffer_from_array(bg_arr, CL_MEM_READ_ONLY); bufs.append(b_bg)
                    b_out = rt.create_empty_buffer(img_f32.nbytes, CL_MEM_WRITE_ONLY); bufs.append(b_out)
                    b_val = rt.create_empty_buffer(h * w, CL_MEM_WRITE_ONLY); bufs.append(b_val)

                    rt.enqueue_2d(
                        "prepare_srgb_capture",
                        w, h,
                        [b_img, b_bg, b_out, b_val, int(w), int(h), int(sw), int(sh), int(apply_haze)],
                    )
                    rt.read_buffer(b_out, lin_out)
                    rt.read_buffer(b_val, valid_out)
                finally:
                    for b in bufs:
                        rt.release_buffer(b)
            self._record_gpu_op()
            return lin_out, valid_out
        except Exception as exc:
            self._record_runtime_fallback("prepare_srgb_capture", exc)
            return None

    def world_to_pixel_grid(
        self,
        wcs: Any,
        ra_1d_deg: np.ndarray,
        dec_1d_deg: np.ndarray,
    ) -> Optional[Tuple[np.ndarray, np.ndarray]]:
        """
        GPU-accelerated TAN-SIP separable grid projection.
        Returns (out_x_f64, out_y_f64) or None to fall back to CPU.
        """
        rt = self._get_active_opencl()
        gw = len(ra_1d_deg)
        gh = len(dec_1d_deg)
        if rt is None or gw * gh < 16384:
            return None

        ra_rad = np.deg2rad(np.asarray(ra_1d_deg, dtype=np.float64))
        dec_rad = np.deg2rad(np.asarray(dec_1d_deg, dtype=np.float64))
        ra0 = math.radians(wcs.crval_ra)
        dec0 = math.radians(wcs.crval_dec)
        sin_d0 = float(math.sin(dec0))
        cos_d0 = float(math.cos(dec0))

        sin_d = np.sin(dec_rad).astype(np.float32)
        cos_d = np.cos(dec_rad).astype(np.float32)
        dra = ra_rad - ra0
        sin_dra = np.sin(dra).astype(np.float32)
        cos_dra = np.cos(dra).astype(np.float32)

        a_sip_arr = np.zeros(8, dtype=np.float32)
        b_sip_arr = np.zeros(8, dtype=np.float32)
        sip_terms = 0
        if wcs.a_sip is not None and wcs.b_sip is not None:
            sip_terms = min(7, len(wcs.a_sip), len(wcs.b_sip))
            a_sip_arr[:sip_terms] = wcs.a_sip[:sip_terms].astype(np.float32)
            b_sip_arr[:sip_terms] = wcs.b_sip[:sip_terms].astype(np.float32)

        inv_sip_norm = 1.0 / float(wcs.sip_norm if wcs.sip_norm > 0.0 else 1.0)
        sip_pad = 0.15 * float(max(wcs.image_width, wcs.image_height))

        bufs: List[Any] = []
        try:
            ox = np.empty((gh, gw), dtype=np.float32)
            oy = np.empty((gh, gw), dtype=np.float32)
            with rt._lock:
                try:
                    b_sd = rt.create_buffer_from_array(sin_d, CL_MEM_READ_ONLY); bufs.append(b_sd)
                    b_cd = rt.create_buffer_from_array(cos_d, CL_MEM_READ_ONLY); bufs.append(b_cd)
                    b_sra = rt.create_buffer_from_array(sin_dra, CL_MEM_READ_ONLY); bufs.append(b_sra)
                    b_cra = rt.create_buffer_from_array(cos_dra, CL_MEM_READ_ONLY); bufs.append(b_cra)
                    b_asip = rt.create_buffer_from_array(a_sip_arr, CL_MEM_READ_ONLY); bufs.append(b_asip)
                    b_bsip = rt.create_buffer_from_array(b_sip_arr, CL_MEM_READ_ONLY); bufs.append(b_bsip)
                    b_ox = rt.create_empty_buffer(ox.nbytes, CL_MEM_WRITE_ONLY); bufs.append(b_ox)
                    b_oy = rt.create_empty_buffer(oy.nbytes, CL_MEM_WRITE_ONLY); bufs.append(b_oy)

                    rt.enqueue_2d(
                        "wcs_world_to_pixel_grid_kernel",
                        gw, gh,
                        [
                            b_sd, b_cd, b_sra, b_cra,
                            b_asip, b_bsip,
                            b_ox, b_oy,
                            int(gw), int(gh),
                            int(wcs.image_width), int(wcs.image_height),
                            float(sin_d0), float(cos_d0),
                            float(wcs.cd_inv[0, 0]), float(wcs.cd_inv[0, 1]),
                            float(wcs.cd_inv[1, 0]), float(wcs.cd_inv[1, 1]),
                            float(wcs.crpix_x), float(wcs.crpix_y),
                            float(inv_sip_norm), int(sip_terms), float(sip_pad),
                        ],
                    )
                    rt.read_buffer(b_ox, ox)
                    rt.read_buffer(b_oy, oy)
                finally:
                    for b in bufs:
                        rt.release_buffer(b)
            self._record_gpu_op()
            return ox.astype(np.float64), oy.astype(np.float64)
        except Exception as exc:
            self._record_runtime_fallback("world_to_pixel_grid", exc)
            return None

    def composite_and_tonemap_chunk(
        self,
        comp_rgb: np.ndarray,
        comp_cov: np.ndarray,
        warped_rgb: np.ndarray,
        warped_f: np.ndarray,
        opacity: float,
        shifts: Tuple[float, float, float] = (0.0, 0.0, 0.0),
        compute_u8: bool = True,
    ) -> Tuple[np.ndarray, np.ndarray, Optional[np.ndarray]]:
        """
        Fused GPU source-over compositing + linear-to-sRGB uint8 tonemapping with CPU fallback.
        Returns (new_comp_rgb, new_comp_cov, chunk_u8_or_None).
        """
        rt = self._get_active_opencl()
        h, w = comp_cov.shape[:2]
        n_px = h * w

        if rt is not None and n_px >= 16384:
            bufs: List[Any] = []
            try:
                c_rgb = np.ascontiguousarray(comp_rgb, dtype=np.float32)
                c_cov = np.ascontiguousarray(comp_cov, dtype=np.float32)
                w_rgb = np.ascontiguousarray(warped_rgb, dtype=np.float32)
                w_f = np.ascontiguousarray(warped_f, dtype=np.float32)
                sky_lin = _cpu_srgb_to_linear(SKY_BG_UINT8.astype(np.float32) / 255.0)
                u8_out = np.empty((h, w, 3), dtype=np.uint8) if compute_u8 else None

                with rt._lock:
                    try:
                        b_crgb = rt.create_buffer_from_array(c_rgb, CL_MEM_READ_WRITE); bufs.append(b_crgb)
                        b_ccov = rt.create_buffer_from_array(c_cov, CL_MEM_READ_WRITE); bufs.append(b_ccov)
                        b_wrgb = rt.create_buffer_from_array(w_rgb, CL_MEM_READ_ONLY); bufs.append(b_wrgb)
                        b_wf = rt.create_buffer_from_array(w_f, CL_MEM_READ_ONLY); bufs.append(b_wf)
                        b_u8 = rt.create_empty_buffer(
                            (n_px * 3) if compute_u8 else 4, CL_MEM_WRITE_ONLY
                        ); bufs.append(b_u8)

                        rt.enqueue_1d(
                            "composite_and_tonemap_chunk",
                            n_px,
                            [
                                b_crgb, b_ccov, b_wrgb, b_wf, b_u8,
                                int(n_px),
                                float(opacity),
                                float(shifts[0]), float(shifts[1]), float(shifts[2]),
                                float(sky_lin[0]), float(sky_lin[1]), float(sky_lin[2]),
                                ctypes.c_ubyte(int(SKY_BG_UINT8[0])),
                                ctypes.c_ubyte(int(SKY_BG_UINT8[1])),
                                ctypes.c_ubyte(int(SKY_BG_UINT8[2])),
                                int(1 if compute_u8 else 0),
                            ],
                        )
                        out_rgb = np.empty_like(c_rgb)
                        out_cov = np.empty_like(c_cov)
                        rt.read_buffer(b_crgb, out_rgb)
                        rt.read_buffer(b_ccov, out_cov)
                        if compute_u8 and u8_out is not None:
                            rt.read_buffer(b_u8, u8_out)
                    finally:
                        for b in bufs:
                            rt.release_buffer(b)
                self._record_gpu_op()
                return out_rgb, out_cov, u8_out
            except Exception as exc:
                self._record_runtime_fallback("composite_and_tonemap_chunk", exc)

        # CPU fallback
        w_adj = warped_rgb
        if any(abs(s) > 1e-8 for s in shifts):
            w_adj = warped_rgb.copy()
            for c in range(3):
                w_adj[..., c] = np.clip(w_adj[..., c] + shifts[c], 0.0, 1.0)
        prev_w = comp_cov * (1.0 - warped_f * opacity)
        new_w = warped_f * (1.0 - comp_cov * (1.0 - opacity))
        out_cov = np.clip(prev_w + new_w, 0.0, 1.0).astype(np.float32)
        safe_cov = np.where(out_cov > 1e-6, out_cov, 1.0)
        out_rgb = np.where(
            out_cov[..., None] > 1e-6,
            (comp_rgb * prev_w[..., None] + w_adj * new_w[..., None]) / safe_cov[..., None],
            0.0,
        ).astype(np.float32)
        u8_out = _cpu_linear_to_chunk_u8(out_rgb, out_cov) if compute_u8 else None
        return out_rgb, out_cov, u8_out

    def linear_to_chunk_u8(self, comp_rgb: np.ndarray, comp_cov: np.ndarray) -> np.ndarray:
        rt = self._get_active_opencl()
        h, w = comp_cov.shape[:2]
        n_px = h * w
        if rt is not None and n_px >= 16384:
            bufs: List[Any] = []
            try:
                c_rgb = np.ascontiguousarray(comp_rgb, dtype=np.float32)
                c_cov = np.ascontiguousarray(comp_cov, dtype=np.float32)
                sky_lin = _cpu_srgb_to_linear(SKY_BG_UINT8.astype(np.float32) / 255.0)
                u8_out = np.empty((h, w, 3), dtype=np.uint8)
                with rt._lock:
                    try:
                        b_rgb = rt.create_buffer_from_array(c_rgb, CL_MEM_READ_ONLY); bufs.append(b_rgb)
                        b_cov = rt.create_buffer_from_array(c_cov, CL_MEM_READ_ONLY); bufs.append(b_cov)
                        b_u8 = rt.create_empty_buffer(n_px * 3, CL_MEM_WRITE_ONLY); bufs.append(b_u8)
                        rt.enqueue_1d(
                            "linear_chunk_to_u8",
                            n_px,
                            [
                                b_rgb, b_cov, b_u8,
                                int(n_px),
                                float(sky_lin[0]), float(sky_lin[1]), float(sky_lin[2]),
                                ctypes.c_ubyte(int(SKY_BG_UINT8[0])),
                                ctypes.c_ubyte(int(SKY_BG_UINT8[1])),
                                ctypes.c_ubyte(int(SKY_BG_UINT8[2])),
                            ],
                        )
                        rt.read_buffer(b_u8, u8_out)
                    finally:
                        for b in bufs:
                            rt.release_buffer(b)
                self._record_gpu_op()
                return u8_out
            except Exception as exc:
                self._record_runtime_fallback("linear_to_chunk_u8", exc)
        return _cpu_linear_to_chunk_u8(comp_rgb, comp_cov)

    def compute_star_dog_and_grad(
        self,
        image_rgb: np.ndarray,
        max_side: int = 2048,
        grad_filter: bool = True,
    ) -> Optional[Tuple[np.ndarray, Optional[np.ndarray], float]]:
        """
        GPU-accelerated star extraction front-end for plate_solver.extract_stars:
          - Rec.709 luminance + optional area downscale to <= max_side
          - Multi-scale Difference-of-Gaussians (sigma 1.2 - sigma 10.0)
          - Optional foreground Sobel gradient map (smooth 6.0 -> Sobel3x3 -> smooth 18.0)
        All intermediate images remain in VRAM.
        Returns (dog, grad_mag_or_None, ds_scale) or None to fall back to CPU.
        """
        rt = self._get_active_opencl()
        h, w = image_rgb.shape[:2]
        if rt is None or h * w < 65536:
            return None

        ds = 1.0
        if max(h, w) > max_side:
            ds = float(max_side) / float(max(h, w))
            ww = max(1, int(round(w * ds)))
            wh = max(1, int(round(h * ds)))
        else:
            ww, wh = w, h

        n_work = ww * wh
        bufs: List[Any] = []
        try:
            img_f32 = np.ascontiguousarray(image_rgb, dtype=np.float32)
            w_s, r_s = _gaussian_1d_weights(1.2)
            w_b, r_b = _gaussian_1d_weights(10.0)
            dog_out = np.empty((wh, ww), dtype=np.float32)
            grad_out = np.empty((wh, ww), dtype=np.float32) if grad_filter else None

            with rt._lock:
                try:
                    b_img = rt.create_buffer_from_array(img_f32, CL_MEM_READ_ONLY); bufs.append(b_img)
                    b_work = rt.create_empty_buffer(n_work * 4, CL_MEM_READ_WRITE); bufs.append(b_work)
                    b_tmp = rt.create_empty_buffer(n_work * 4, CL_MEM_READ_WRITE); bufs.append(b_tmp)
                    b_bs = rt.create_empty_buffer(n_work * 4, CL_MEM_READ_WRITE); bufs.append(b_bs)
                    b_bb = rt.create_empty_buffer(n_work * 4, CL_MEM_READ_WRITE); bufs.append(b_bb)
                    b_dog = rt.create_empty_buffer(n_work * 4, CL_MEM_WRITE_ONLY); bufs.append(b_dog)
                    b_ws = rt.create_buffer_from_array(w_s, CL_MEM_READ_ONLY); bufs.append(b_ws)
                    b_wb = rt.create_buffer_from_array(w_b, CL_MEM_READ_ONLY); bufs.append(b_wb)

                    # 1. RGB -> luminance + downscale
                    rt.enqueue_2d("rgb_to_luma_resize", ww, wh, [b_img, b_work, int(w), int(h), int(ww), int(wh)])
                    # Release large input buffer right away to keep peak VRAM small
                    rt.release_buffer(b_img)
                    bufs.remove(b_img)

                    # 2. blur_s (sigma 1.2)
                    rt.enqueue_2d("sep_conv_h", ww, wh, [b_work, b_tmp, b_ws, int(ww), int(wh), int(r_s)])
                    rt.enqueue_2d("sep_conv_v", ww, wh, [b_tmp, b_bs, b_ws, int(ww), int(wh), int(r_s)])

                    # 3. blur_b (sigma 10.0)
                    rt.enqueue_2d("sep_conv_h", ww, wh, [b_work, b_tmp, b_wb, int(ww), int(wh), int(r_b)])
                    rt.enqueue_2d("sep_conv_v", ww, wh, [b_tmp, b_bb, b_wb, int(ww), int(wh), int(r_b)])

                    # 4. dog = blur_s - blur_b
                    rt.enqueue_1d("sub_buffers", n_work, [b_bs, b_bb, b_dog, int(n_work)])
                    rt.read_buffer(b_dog, dog_out)

                    if grad_filter and grad_out is not None:
                        w_g6, r_g6 = _gaussian_1d_weights(6.0)
                        w_g18, r_g18 = _gaussian_1d_weights(18.0)
                        b_wg6 = rt.create_buffer_from_array(w_g6, CL_MEM_READ_ONLY); bufs.append(b_wg6)
                        b_wg18 = rt.create_buffer_from_array(w_g18, CL_MEM_READ_ONLY); bufs.append(b_wg18)

                        # Reuse b_bs as smooth_grad, b_bb as raw sobel mag, b_dog as final blurred grad_mag
                        rt.enqueue_2d("sep_conv_h", ww, wh, [b_work, b_tmp, b_wg6, int(ww), int(wh), int(r_g6)])
                        rt.enqueue_2d("sep_conv_v", ww, wh, [b_tmp, b_bs, b_wg6, int(ww), int(wh), int(r_g6)])
                        rt.enqueue_2d("sobel3x3_hypot", ww, wh, [b_bs, b_bb, int(ww), int(wh)])
                        rt.enqueue_2d("sep_conv_h", ww, wh, [b_bb, b_tmp, b_wg18, int(ww), int(wh), int(r_g18)])
                        rt.enqueue_2d("sep_conv_v", ww, wh, [b_tmp, b_bs, b_wg18, int(ww), int(wh), int(r_g18)])
                        rt.read_buffer(b_bs, grad_out)
                finally:
                    for b in bufs:
                        rt.release_buffer(b)

            self._record_gpu_op()
            return dog_out, grad_out, ds
        except Exception as exc:
            self._record_runtime_fallback("compute_star_dog_and_grad", exc)
            return None


_ACCEL_LOCK = threading.Lock()
_ACCEL_INSTANCE: Optional[HardwareAccelerator] = None


def get_accelerator() -> HardwareAccelerator:
    global _ACCEL_INSTANCE
    if _ACCEL_INSTANCE is not None:
        return _ACCEL_INSTANCE
    with _ACCEL_LOCK:
        if _ACCEL_INSTANCE is None:
            _ACCEL_INSTANCE = HardwareAccelerator()
        return _ACCEL_INSTANCE
