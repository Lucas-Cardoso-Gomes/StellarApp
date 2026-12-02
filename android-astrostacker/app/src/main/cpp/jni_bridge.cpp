#include <jni.h>
#include <string>
#include <vector>

#include "raw_demosaic.hpp"
#include "sigma_stacker.hpp"

namespace {

std::string jstringToStdString(JNIEnv* env, jstring jstr) {
    if (!jstr) return {};
    const char* chars = env->GetStringUTFChars(jstr, nullptr);
    std::string out(chars ? chars : "");
    if (chars) env->ReleaseStringUTFChars(jstr, chars);
    return out;
}

} // namespace

extern "C" {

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
    jfloat sigmaKappa,
    jint sigmaIterations,
    jobject progressCallback
) {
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

    if (blackLevelArr && env->GetArrayLength(blackLevelArr) >= 4) {
        jfloat* bl = env->GetFloatArrayElements(blackLevelArr, nullptr);
        if (bl) {
            for (int c = 0; c < 4; ++c) cfg.blackLevel[c] = bl[c];
            env->ReleaseFloatArrayElements(blackLevelArr, bl, JNI_ABORT);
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
        if (!progressCallback || !onProgressMethod) return;
        jstring jStage = env->NewStringUTF(stage.c_str());
        jstring jDetail = env->NewStringUTF(detail.c_str());
        env->CallVoidMethod(progressCallback, onProgressMethod, jStage, static_cast<jfloat>(progress), jDetail);
        env->DeleteLocalRef(jStage);
        env->DeleteLocalRef(jDetail);
    };

    const astro::StackResult result = astro::alignAndStackSession(
        paths,
        jstringToStdString(env, workDir),
        jstringToStdString(env, outputTiffPath),
        jstringToStdString(env, outputPreviewJpgPath),
        cfg,
        cb
    );

    return result.success ? static_cast<jint>(result.alignedFrames) : -2;
}

} // extern "C"
