#include <jni.h>
#include <array>
#include <exception>
#include <string>
#include <vector>
#include <opencv2/core.hpp>

#include "multi_cam_fusion.hpp"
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

        if (outMetricsArr && env->GetArrayLength(outMetricsArr) >= 6) {
            jfloat metrics[6] = {
                static_cast<jfloat>(result.alignedFrames),
                static_cast<jfloat>(result.skippedFrames),
                static_cast<jfloat>(result.starCount),
                static_cast<jfloat>(result.medianFwhmPx),
                result.darkSubtracted ? 1.0f : 0.0f,
                result.cancelled ? 1.0f : 0.0f
            };
            env->SetFloatArrayRegion(outMetricsArr, 0, 6, metrics);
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

JNIEXPORT jboolean JNICALL
Java_com_astrostacker_nativebridge_NativeStackerBridge_nativeFuseMultiCameraTiffs(
    JNIEnv* env,
    jobject /* thiz */,
    jobjectArray layerTiffPaths,
    jfloatArray focalLengthsMmArr,
    jfloatArray sensorWidthsMmArr,
    jfloatArray sensorHeightsMmArr,
    jintArray sensorOrientationsArr,
    jstring outputTiffPath,
    jstring outputPreviewJpgPath,
    jint stretchMode,
    jfloatArray outMetricsArr,
    jobject progressCallback
) {
    try {
        if (!layerTiffPaths || !outputTiffPath || !outputPreviewJpgPath) {
            return JNI_FALSE;
        }
        const jsize count = env->GetArrayLength(layerTiffPaths);
        if (count < 2) return JNI_FALSE;

        std::vector<float> focals(count, 5.0f);
        std::vector<float> sWidths(count, 6.4f);
        std::vector<float> sHeights(count, 4.8f);
        std::vector<int> sOrients(count, 90);

        if (focalLengthsMmArr && env->GetArrayLength(focalLengthsMmArr) >= count) {
            jfloat* ptr = env->GetFloatArrayElements(focalLengthsMmArr, nullptr);
            if (ptr) {
                for (jsize i = 0; i < count; ++i) focals[i] = ptr[i];
                env->ReleaseFloatArrayElements(focalLengthsMmArr, ptr, JNI_ABORT);
            }
        }
        if (sensorWidthsMmArr && env->GetArrayLength(sensorWidthsMmArr) >= count) {
            jfloat* ptr = env->GetFloatArrayElements(sensorWidthsMmArr, nullptr);
            if (ptr) {
                for (jsize i = 0; i < count; ++i) sWidths[i] = ptr[i];
                env->ReleaseFloatArrayElements(sensorWidthsMmArr, ptr, JNI_ABORT);
            }
        }
        if (sensorHeightsMmArr && env->GetArrayLength(sensorHeightsMmArr) >= count) {
            jfloat* ptr = env->GetFloatArrayElements(sensorHeightsMmArr, nullptr);
            if (ptr) {
                for (jsize i = 0; i < count; ++i) sHeights[i] = ptr[i];
                env->ReleaseFloatArrayElements(sensorHeightsMmArr, ptr, JNI_ABORT);
            }
        }
        if (sensorOrientationsArr && env->GetArrayLength(sensorOrientationsArr) >= count) {
            jint* ptr = env->GetIntArrayElements(sensorOrientationsArr, nullptr);
            if (ptr) {
                for (jsize i = 0; i < count; ++i) sOrients[i] = ptr[i];
                env->ReleaseIntArrayElements(sensorOrientationsArr, ptr, JNI_ABORT);
            }
        }

        std::vector<astro::MultiCamLayerSpec> layers(count);
        for (jsize i = 0; i < count; ++i) {
            auto jstr = static_cast<jstring>(env->GetObjectArrayElement(layerTiffPaths, i));
            layers[i].tiffPath = jstringToStdString(env, jstr);
            layers[i].focalLengthMm = focals[i];
            layers[i].sensorWidthMm = sWidths[i];
            layers[i].sensorHeightMm = sHeights[i];
            layers[i].sensorOrientation = sOrients[i];
            env->DeleteLocalRef(jstr);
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

        const astro::MultiCamFusionResult res = astro::fuseMultiCameraLinearTiffs(
            layers,
            jstringToStdString(env, outputTiffPath),
            jstringToStdString(env, outputPreviewJpgPath),
            static_cast<int>(stretchMode),
            cb
        );

        if (outMetricsArr && env->GetArrayLength(outMetricsArr) >= 6) {
            jfloat m[6] = {
                static_cast<jfloat>(res.outWidth),
                static_cast<jfloat>(res.outHeight),
                static_cast<jfloat>(res.fusedLayers),
                static_cast<jfloat>(res.totalInliers),
                static_cast<jfloat>(res.starCount),
                res.medianFwhmPx
            };
            env->SetFloatArrayRegion(outMetricsArr, 0, 6, m);
        }

        if (!res.success && !astro::isStackCancelled() && !res.errorMessage.empty()) {
            throwJavaRuntimeException(env, res.errorMessage.c_str());
        }
        return res.success ? JNI_TRUE : JNI_FALSE;
    } catch (const cv::Exception& e) {
        throwJavaRuntimeException(env, e.what());
        return JNI_FALSE;
    } catch (const std::exception& e) {
        throwJavaRuntimeException(env, e.what());
        return JNI_FALSE;
    } catch (...) {
        throwJavaRuntimeException(env, "Erro nativo em nativeFuseMultiCameraTiffs");
        return JNI_FALSE;
    }
}

} // extern "C"
