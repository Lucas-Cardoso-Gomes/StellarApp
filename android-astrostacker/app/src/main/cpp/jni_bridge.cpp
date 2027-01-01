#include <jni.h>
#include <array>
#include <exception>
#include <string>
#include <vector>
#include <opencv2/core.hpp>

#include "npu_calibrator.hpp"
#include "raw_demosaic.hpp"
#include "sigma_stacker.hpp"
#include "stretch_export.hpp"

namespace {

std::string jstringToStdString(JNIEnv* env, jstring jstr) {
    if (!jstr) return {};
    const char* chars = env->GetStringUTFChars(jstr, nullptr);
    std::string out(chars ? chars : "");
    if (chars) env->ReleaseStringUTFChars(jstr, chars);
    return out;
}

void throwJavaRuntimeException(JNIEnv* env, const char* msg) {
    if (!env || env->ExceptionCheck()) return;
    jclass exCls = env->FindClass("java/lang/RuntimeException");
    if (exCls) {
        env->ThrowNew(exCls, msg ? msg : "Erro nativo desconhecido");
        env->DeleteLocalRef(exCls);
    }
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_astrostacker_nativebridge_NativeStackerBridge_nativeRequestCancel(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    astro::requestStackCancel();
}

JNIEXPORT void JNICALL
Java_com_astrostacker_nativebridge_NativeStackerBridge_nativeResetCancel(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    astro::resetStackCancel();
}

JNIEXPORT jboolean JNICALL
Java_com_astrostacker_nativebridge_NativeStackerBridge_nativeSaveRawFrame(
    JNIEnv* env,
    jobject /* thiz */,
    jobject rawByteBuffer,
    jint width,
    jint height,
    jint rowStrideBytes,
    jstring outputPath
) {
    try {
        if (!rawByteBuffer || !outputPath) return JNI_FALSE;

        const auto* ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(rawByteBuffer));
        const jlong capacity = env->GetDirectBufferCapacity(rawByteBuffer);
        if (!ptr || capacity <= 0) return JNI_FALSE;

        const std::string outPathStr = jstringToStdString(env, outputPath);
        const bool ok = astro::saveRaw16Buffer(
            ptr,
            static_cast<int>(capacity),
            static_cast<int>(width),
            static_cast<int>(height),
            static_cast<int>(rowStrideBytes),
            outPathStr
        );
        return ok ? JNI_TRUE : JNI_FALSE;
    } catch (const cv::Exception& e) {
        throwJavaRuntimeException(env, e.what());
        return JNI_FALSE;
    } catch (const std::exception& e) {
        throwJavaRuntimeException(env, e.what());
        return JNI_FALSE;
    } catch (...) {
        throwJavaRuntimeException(env, "Erro nativo desconhecido em nativeSaveRawFrame");
        return JNI_FALSE;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_astrostacker_nativebridge_NativeStackerBridge_nativeBuildMasterDark(
    JNIEnv* env,
    jobject /* thiz */,
    jobjectArray darkFramePaths,
    jint width,
    jint height,
    jstring outputPath
) {
    try {
        if (!darkFramePaths || !outputPath) return JNI_FALSE;
        const jsize count = env->GetArrayLength(darkFramePaths);
        std::vector<std::string> paths;
        paths.reserve(count);
        for (jsize i = 0; i < count; ++i) {
            auto jstr = static_cast<jstring>(env->GetObjectArrayElement(darkFramePaths, i));
            paths.push_back(jstringToStdString(env, jstr));
            env->DeleteLocalRef(jstr);
        }
        std::string errMsg;
        const bool ok = astro::buildMasterDarkRaw16(
            paths,
            static_cast<int>(width),
            static_cast<int>(height),
            jstringToStdString(env, outputPath),
            errMsg
        );
        if (!ok && !astro::isStackCancelled() && !errMsg.empty()) {
            throwJavaRuntimeException(env, errMsg.c_str());
        }
        return ok ? JNI_TRUE : JNI_FALSE;
    } catch (const cv::Exception& e) {
        throwJavaRuntimeException(env, e.what());
        return JNI_FALSE;
    } catch (const std::exception& e) {
        throwJavaRuntimeException(env, e.what());
        return JNI_FALSE;
    } catch (...) {
        throwJavaRuntimeException(env, "Erro nativo desconhecido em nativeBuildMasterDark");
        return JNI_FALSE;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_astrostacker_nativebridge_NativeStackerBridge_nativeMeasureFlatExposure(
    JNIEnv* env,
    jobject /* thiz */,
    jstring rawPath,
    jint width,
    jint height,
    jfloatArray blackLevelArr,
    jfloat whiteLevel,
    jfloatArray outStatsArr
) {
    try {
        if (!rawPath || !outStatsArr || env->GetArrayLength(outStatsArr) < 2) return JNI_FALSE;
        float bl[4] = {0.0f, 0.0f, 0.0f, 0.0f};
        if (blackLevelArr && env->GetArrayLength(blackLevelArr) >= 4) {
            jfloat* ptr = env->GetFloatArrayElements(blackLevelArr, nullptr);
            if (ptr) {
                for (int c = 0; c < 4; ++c) bl[c] = ptr[c];
                env->ReleaseFloatArrayElements(blackLevelArr, ptr, JNI_ABORT);
            }
        }
        float centerMedNorm = 0.0f;
        float satPct = 0.0f;
        const bool ok = astro::measureRawFlatExposure(
            jstringToStdString(env, rawPath),
            static_cast<int>(width),
            static_cast<int>(height),
            bl,
            static_cast<float>(whiteLevel),
            centerMedNorm,
            satPct
        );
        if (!ok) return JNI_FALSE;
        jfloat stats[2] = {centerMedNorm, satPct};
        env->SetFloatArrayRegion(outStatsArr, 0, 2, stats);
        return JNI_TRUE;
    } catch (const cv::Exception& e) {
        throwJavaRuntimeException(env, e.what());
        return JNI_FALSE;
    } catch (const std::exception& e) {
        throwJavaRuntimeException(env, e.what());
        return JNI_FALSE;
    } catch (...) {
        throwJavaRuntimeException(env, "Erro nativo desconhecido em nativeMeasureFlatExposure");
        return JNI_FALSE;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_astrostacker_nativebridge_NativeStackerBridge_nativeBuildMasterFlat(
    JNIEnv* env,
    jobject /* thiz */,
    jobjectArray flatFramePaths,
    jint width,
    jint height,
    jfloatArray perFrameBlackLevelsArr,
    jfloatArray perFrameWhiteLevelsArr,
    jstring outputPath,
    jfloatArray outMetricsArr
) {
    try {
        if (!flatFramePaths || !outputPath) return JNI_FALSE;
        const jsize count = env->GetArrayLength(flatFramePaths);
        std::vector<std::string> paths;
        paths.reserve(count);
        for (jsize i = 0; i < count; ++i) {
            auto jstr = static_cast<jstring>(env->GetObjectArrayElement(flatFramePaths, i));
            paths.push_back(jstringToStdString(env, jstr));
            env->DeleteLocalRef(jstr);
        }

        std::vector<std::array<float, 4>> frameBl;
        if (perFrameBlackLevelsArr && env->GetArrayLength(perFrameBlackLevelsArr) >= count * 4) {
            jfloat* pbl = env->GetFloatArrayElements(perFrameBlackLevelsArr, nullptr);
            if (pbl) {
                frameBl.resize(count);
                for (jsize i = 0; i < count; ++i) {
                    frameBl[i] = {pbl[i * 4], pbl[i * 4 + 1], pbl[i * 4 + 2], pbl[i * 4 + 3]};
                }
                env->ReleaseFloatArrayElements(perFrameBlackLevelsArr, pbl, JNI_ABORT);
            }
        }

        std::vector<float> frameWl;
        if (perFrameWhiteLevelsArr && env->GetArrayLength(perFrameWhiteLevelsArr) >= count) {
            jfloat* pwl = env->GetFloatArrayElements(perFrameWhiteLevelsArr, nullptr);
            if (pwl) {
                frameWl.assign(pwl, pwl + count);
                env->ReleaseFloatArrayElements(perFrameWhiteLevelsArr, pwl, JNI_ABORT);
            }
        }

        astro::FlatBuildMetrics metrics;
        std::string errMsg;
        const bool ok = astro::buildMasterFlatGain16(
            paths,
            static_cast<int>(width),
            static_cast<int>(height),
            frameBl,
            frameWl,
            jstringToStdString(env, outputPath),
            metrics,
            errMsg
        );
        if (ok && outMetricsArr && env->GetArrayLength(outMetricsArr) >= 4) {
            jfloat m[4] = {
                metrics.centerMedianNorm,
                metrics.cornerToCenterRatio,
                metrics.maxGain,
                metrics.saturatedPct
            };
            env->SetFloatArrayRegion(outMetricsArr, 0, 4, m);
        }
        if (!ok && !astro::isStackCancelled() && !errMsg.empty()) {
            throwJavaRuntimeException(env, errMsg.c_str());
        }
        return ok ? JNI_TRUE : JNI_FALSE;
    } catch (const cv::Exception& e) {
        throwJavaRuntimeException(env, e.what());
        return JNI_FALSE;
    } catch (const std::exception& e) {
        throwJavaRuntimeException(env, e.what());
        return JNI_FALSE;
    } catch (...) {
        throwJavaRuntimeException(env, "Erro nativo desconhecido em nativeBuildMasterFlat");
        return JNI_FALSE;
    }
}

JNIEXPORT jint JNICALL
Java_com_astrostacker_nativebridge_NativeStackerBridge_nativeStackSession(
    JNIEnv* env,
    jobject /* thiz */,
    jobjectArray rawFramePaths,
    jstring workDir,
    jstring outputTiffPath,
    jstring outputPreviewJpgPath,
    jint width,
    jint height,
    jint cfaPattern,
    jfloatArray blackLevelArr,
    jfloat whiteLevel,
    jfloatArray perFrameBlackLevelsArr,
    jfloatArray perFrameWhiteLevelsArr,
    jfloatArray lensShadingMapArr,
    jint lensShadingCols,
    jint lensShadingRows,
    jfloatArray wbGainsRgbArr,
    jfloatArray colorMatrixRgbArr,
    jstring masterDarkPath,
    jfloatArray masterDarkBlackLevelArr,
    jstring masterFlatPath,
    jint stretchMode,
    jfloat sigmaKappa,
    jint sigmaIterations,
    jfloatArray outMetricsArr,
    jobject progressCallback
) {
    try {
        if (!rawFramePaths || !workDir || !outputTiffPath || !outputPreviewJpgPath) {
            return -1;
        }

        const jsize count = env->GetArrayLength(rawFramePaths);
        std::vector<std::string> paths;
        paths.reserve(count);
        for (jsize i = 0; i < count; ++i) {
            auto jstr = static_cast<jstring>(env->GetObjectArrayElement(rawFramePaths, i));
            paths.push_back(jstringToStdString(env, jstr));
            env->DeleteLocalRef(jstr);
        }

        astro::StackConfig cfg;
        cfg.width = static_cast<int>(width);
        cfg.height = static_cast<int>(height);
        cfg.cfaPattern = static_cast<int>(cfaPattern);
        cfg.whiteLevel = static_cast<float>(whiteLevel);
        cfg.sigmaKappa = static_cast<float>(sigmaKappa);
        cfg.sigmaIterations = static_cast<int>(sigmaIterations);
        cfg.stretchMode = static_cast<int>(stretchMode);

        if (blackLevelArr && env->GetArrayLength(blackLevelArr) >= 4) {
            jfloat* bl = env->GetFloatArrayElements(blackLevelArr, nullptr);
            if (bl) {
                for (int c = 0; c < 4; ++c) cfg.blackLevel[c] = bl[c];
                env->ReleaseFloatArrayElements(blackLevelArr, bl, JNI_ABORT);
            }
        }

        if (perFrameBlackLevelsArr && env->GetArrayLength(perFrameBlackLevelsArr) >= count * 4) {
            jfloat* pbl = env->GetFloatArrayElements(perFrameBlackLevelsArr, nullptr);
            if (pbl) {
                cfg.frameBlackLevels.resize(count);
                for (jsize i = 0; i < count; ++i) {
                    cfg.frameBlackLevels[i] = {pbl[i * 4], pbl[i * 4 + 1], pbl[i * 4 + 2], pbl[i * 4 + 3]};
                }
                env->ReleaseFloatArrayElements(perFrameBlackLevelsArr, pbl, JNI_ABORT);
            }
        }

        if (perFrameWhiteLevelsArr && env->GetArrayLength(perFrameWhiteLevelsArr) >= count) {
            jfloat* pwl = env->GetFloatArrayElements(perFrameWhiteLevelsArr, nullptr);
            if (pwl) {
                cfg.frameWhiteLevels.assign(pwl, pwl + count);
                env->ReleaseFloatArrayElements(perFrameWhiteLevelsArr, pwl, JNI_ABORT);
            }
        }

        if (lensShadingMapArr && lensShadingCols >= 2 && lensShadingRows >= 2) {
            const jsize shadingLen = env->GetArrayLength(lensShadingMapArr);
            const jsize needed = lensShadingCols * lensShadingRows * 4;
            if (shadingLen >= needed) {
                jfloat* sm = env->GetFloatArrayElements(lensShadingMapArr, nullptr);
                if (sm) {
                    cfg.lensShadingMap.assign(sm, sm + needed);
                    cfg.lensShadingCols = static_cast<int>(lensShadingCols);
                    cfg.lensShadingRows = static_cast<int>(lensShadingRows);
                    env->ReleaseFloatArrayElements(lensShadingMapArr, sm, JNI_ABORT);
                }
            }
        }

        if (wbGainsRgbArr && env->GetArrayLength(wbGainsRgbArr) >= 3) {
            jfloat* wb = env->GetFloatArrayElements(wbGainsRgbArr, nullptr);
            if (wb) {
                for (int c = 0; c < 3; ++c) cfg.wbGainsRgb[c] = wb[c];
                env->ReleaseFloatArrayElements(wbGainsRgbArr, wb, JNI_ABORT);
            }
        }

        if (colorMatrixRgbArr && env->GetArrayLength(colorMatrixRgbArr) >= 9) {
            jfloat* cm = env->GetFloatArrayElements(colorMatrixRgbArr, nullptr);
            if (cm) {
                for (int i = 0; i < 9; ++i) cfg.colorMatrixRgb[i] = cm[i];
                env->ReleaseFloatArrayElements(colorMatrixRgbArr, cm, JNI_ABORT);
            }
        }

        if (masterDarkPath) {
            const std::string darkStr = jstringToStdString(env, masterDarkPath);
            if (!darkStr.empty()) {
                cfg.masterDarkPath = darkStr;
                cfg.hasMasterDark = true;
                if (masterDarkBlackLevelArr && env->GetArrayLength(masterDarkBlackLevelArr) >= 4) {
                    jfloat* dbl = env->GetFloatArrayElements(masterDarkBlackLevelArr, nullptr);
                    if (dbl) {
                        for (int c = 0; c < 4; ++c) cfg.masterDarkBlackLevel[c] = dbl[c];
                        env->ReleaseFloatArrayElements(masterDarkBlackLevelArr, dbl, JNI_ABORT);
                    }
                }
            }
        }

        if (masterFlatPath) {
            const std::string flatStr = jstringToStdString(env, masterFlatPath);
            if (!flatStr.empty()) {
                cfg.masterFlatPath = flatStr;
                cfg.hasMasterFlat = true;
            }
        }

        jmethodID onProgressMethod = nullptr;
        if (progressCallback) {
            jclass cbClass = env->GetObjectClass(progressCallback);
            if (cbClass) {
                onProgressMethod = env->GetMethodID(
                    cbClass, "onProgress", "(Ljava/lang/String;FLjava/lang/String;)V"
                );
                env->DeleteLocalRef(cbClass);
            }
        }

        auto cb = [&](const std::string& stage, float progress, const std::string& detail) {
            if (!progressCallback || !onProgressMethod || env->ExceptionCheck()) return;
            jstring jStage = env->NewStringUTF(stage.c_str());
            jstring jDetail = env->NewStringUTF(detail.c_str());
            env->CallVoidMethod(progressCallback, onProgressMethod, jStage, static_cast<jfloat>(progress), jDetail);
            env->DeleteLocalRef(jStage);
            env->DeleteLocalRef(jDetail);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            }
        };

        const astro::StackResult result = astro::alignAndStackSession(
            paths,
            jstringToStdString(env, workDir),
            jstringToStdString(env, outputTiffPath),
            jstringToStdString(env, outputPreviewJpgPath),
            cfg,
            cb
        );

        if (outMetricsArr) {
            const jsize mLen = env->GetArrayLength(outMetricsArr);
            if (mLen >= 6) {
                jfloat metrics[7] = {
                    static_cast<jfloat>(result.alignedFrames),
                    static_cast<jfloat>(result.skippedFrames),
                    static_cast<jfloat>(result.starCount),
                    static_cast<jfloat>(result.medianFwhmPx),
                    result.darkSubtracted ? 1.0f : 0.0f,
                    result.cancelled ? 1.0f : 0.0f,
                    result.flatApplied ? 1.0f : 0.0f
                };
                env->SetFloatArrayRegion(outMetricsArr, 0, (mLen >= 7) ? 7 : 6, metrics);
            }
        }

        if (result.cancelled) {
            return -3;
        }
        if (!result.success) {
            if (!result.message.empty()) {
                throwJavaRuntimeException(env, result.message.c_str());
            }
            return -2;
        }
        return static_cast<jint>(result.alignedFrames);
    } catch (const cv::Exception& e) {
        throwJavaRuntimeException(env, e.what());
        return -4;
    } catch (const std::exception& e) {
        throwJavaRuntimeException(env, e.what());
        return -4;
    } catch (...) {
        throwJavaRuntimeException(env, "Erro nativo desconhecido em nativeStackSession");
        return -4;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_astrostacker_nativebridge_NativeStackerBridge_nativeRestretchTiff(
    JNIEnv* env,
    jobject /* thiz */,
    jstring inputTiffPath,
    jstring outputPreviewJpgPath,
    jint stretchMode
) {
    try {
        if (!inputTiffPath || !outputPreviewJpgPath) return JNI_FALSE;
        const bool ok = astro::restretchLinearTiffToJpeg(
            jstringToStdString(env, inputTiffPath),
            jstringToStdString(env, outputPreviewJpgPath),
            static_cast<int>(stretchMode),
            93
        );
        return ok ? JNI_TRUE : JNI_FALSE;
    } catch (const cv::Exception& e) {
        throwJavaRuntimeException(env, e.what());
        return JNI_FALSE;
    } catch (const std::exception& e) {
        throwJavaRuntimeException(env, e.what());
        return JNI_FALSE;
    } catch (...) {
        throwJavaRuntimeException(env, "Erro nativo desconhecido em nativeRestretchTiff");
        return JNI_FALSE;
    }
}

JNIEXPORT jstring JNICALL
Java_com_astrostacker_nativebridge_NativeStackerBridge_nativeGetHardwareAcceleratorInfo(
    JNIEnv* env,
    jobject /* thiz */
) {
    try {
        const std::string summary = astro::getHardwareAcceleratorSummary();
        return env->NewStringUTF(summary.c_str());
    } catch (const std::exception&) {
        return env->NewStringUTF("ARMv8 NEON SIMD");
    } catch (...) {
        return env->NewStringUTF("ARMv8 NEON SIMD");
    }
}

JNIEXPORT jstring JNICALL
Java_com_astrostacker_nativebridge_NativeStackerBridge_nativeAnalyzeRawCalibrationFile(
    JNIEnv* env,
    jobject /* thiz */,
    jstring rawPath,
    jint width,
    jint height,
    jint cfaPattern,
    jfloatArray blackLevelArr,
    jfloat whiteLevel,
    jfloatArray outMetricsArr
) {
    try {
        if (!rawPath || !outMetricsArr || env->GetArrayLength(outMetricsArr) < 20) {
            return env->NewStringUTF("");
        }

        float bl[4] = {0.0f, 0.0f, 0.0f, 0.0f};
        if (blackLevelArr && env->GetArrayLength(blackLevelArr) >= 4) {
            jfloat* blPtr = env->GetFloatArrayElements(blackLevelArr, nullptr);
            if (blPtr) {
                for (int c = 0; c < 4; ++c) bl[c] = blPtr[c];
                env->ReleaseFloatArrayElements(blackLevelArr, blPtr, JNI_ABORT);
            }
        }

        astro::RawCalibrationAnalysis analysis;
        const bool ok = astro::analyzeRawCalibrationFrame(
            jstringToStdString(env, rawPath),
            static_cast<int>(width),
            static_cast<int>(height),
            static_cast<int>(cfaPattern),
            bl,
            static_cast<float>(whiteLevel),
            analysis
        );
        if (!ok) {
            return env->NewStringUTF("");
        }

        jfloat metrics[20] = {
            analysis.blackFloorAdu,
            analysis.whiteCeilingAdu,
            analysis.effectiveWhiteLevel,
            analysis.skyMedianLinear,
            analysis.skyP90Linear,
            analysis.frameP999Linear,
            analysis.skyNoiseSigmaLinear,
            analysis.totalSaturatedPct,
            analysis.skySaturatedPct,
            analysis.headroomStops,
            static_cast<jfloat>(analysis.starCount),
            analysis.medianFwhmPx,
            analysis.sharpnessEnergy,
            analysis.npuSkyScore,
            analysis.npuHighlightScore,
            analysis.npuSharpnessScore,
            analysis.npuHorizonGlare,
            analysis.npuRecommendedEvShift,
            analysis.npuOverallScore,
            analysis.inferenceTimeMs
        };
        env->SetFloatArrayRegion(outMetricsArr, 0, 20, metrics);
        return env->NewStringUTF(analysis.acceleratorUsed.c_str());
    } catch (const cv::Exception& e) {
        throwJavaRuntimeException(env, e.what());
        return env->NewStringUTF("");
    } catch (const std::exception& e) {
        throwJavaRuntimeException(env, e.what());
        return env->NewStringUTF("");
    } catch (...) {
        throwJavaRuntimeException(env, "Erro nativo em nativeAnalyzeRawCalibrationFile");
        return env->NewStringUTF("");
    }
}

} // extern "C"
