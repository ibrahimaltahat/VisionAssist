#include <jni.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <mutex>
#include <new>
#include <vector>

#include "cpu.h"
#include "mat.h"
#include "net.h"

namespace {

constexpr const char* kLogTag = "VisionAssistYoloJni";

// Verified directly from assets/yolo26n/model.ncnn.param & metadata.yaml:
// - Input blob:  "in0"  (3 x 640 x 640 RGB normalized by 1/255.0f)
// - Output blob: "out0" (2D ncnn::Mat with h = 84 [4 bbox + 80 sigmoid class probs], w = 8400 anchors)
constexpr const char* kInputBlobName = "in0";
constexpr const char* kOutputBlobName = "out0";
constexpr int kModelInputSize = 640;
constexpr int kNumClasses = 80;
constexpr int kExpectedChannels = 4 + kNumClasses;
constexpr int kFieldsPerDetection = 6; // classId, confidence, xMin, yMin, xMax, yMax
constexpr float kLetterboxPadValue = 114.0f;

struct RawDetection {
    int classId;
    float confidence;
    float xMin;
    float yMin;
    float xMax;
    float yMax;
};

struct YoloNcnnContext {
    ncnn::Net net;
    std::mutex mutex;
    std::vector<unsigned char> rotateBuffer;
};

inline float clamp01(float value) {
    return std::max(0.0f, std::min(1.0f, value));
}

float computeIoU(const RawDetection& a, const RawDetection& b) {
    const float interX1 = std::max(a.xMin, b.xMin);
    const float interY1 = std::max(a.yMin, b.yMin);
    const float interX2 = std::min(a.xMax, b.xMax);
    const float interY2 = std::min(a.yMax, b.yMax);

    const float interW = std::max(0.0f, interX2 - interX1);
    const float interH = std::max(0.0f, interY2 - interY1);
    const float interArea = interW * interH;
    if (interArea <= 0.0f) {
        return 0.0f;
    }

    const float areaA = std::max(0.0f, a.xMax - a.xMin) * std::max(0.0f, a.yMax - a.yMin);
    const float areaB = std::max(0.0f, b.xMax - b.xMin) * std::max(0.0f, b.yMax - b.yMin);
    const float unionArea = areaA + areaB - interArea;
    return unionArea > 0.0f ? (interArea / unionArea) : 0.0f;
}

std::vector<RawDetection> applyClassAwareNms(
    std::vector<RawDetection>& candidates,
    float iouThreshold
) {
    std::sort(
        candidates.begin(),
        candidates.end(),
        [](const RawDetection& a, const RawDetection& b) {
            return a.confidence > b.confidence;
        }
    );

    std::vector<RawDetection> kept;
    kept.reserve(candidates.size());
    std::vector<bool> suppressed(candidates.size(), false);

    for (size_t i = 0; i < candidates.size(); ++i) {
        if (suppressed[i]) {
            continue;
        }
        const RawDetection& current = candidates[i];
        kept.push_back(current);

        for (size_t j = i + 1; j < candidates.size(); ++j) {
            if (suppressed[j] || candidates[j].classId != current.classId) {
                continue;
            }
            if (computeIoU(current, candidates[j]) > iouThreshold) {
                suppressed[j] = true;
            }
        }
    }

    return kept;
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_visionassist_ai_vision_YoloNcnnNative_nativeInit(
    JNIEnv* env,
    jobject /* thiz */,
    jobject assetManager,
    jstring paramAssetPath,
    jstring binAssetPath
) {
    if (assetManager == nullptr || paramAssetPath == nullptr || binAssetPath == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "nativeInit called with null argument");
        return 0L;
    }

    AAssetManager* mgr = AAssetManager_fromJava(env, assetManager);
    if (mgr == nullptr) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "Failed to obtain AAssetManager");
        return 0L;
    }

    const char* paramPath = env->GetStringUTFChars(paramAssetPath, nullptr);
    const char* binPath = env->GetStringUTFChars(binAssetPath, nullptr);
    if (paramPath == nullptr || binPath == nullptr) {
        if (paramPath != nullptr) env->ReleaseStringUTFChars(paramAssetPath, paramPath);
        if (binPath != nullptr) env->ReleaseStringUTFChars(binAssetPath, binPath);
        return 0L;
    }

    auto* ctx = new (std::nothrow) YoloNcnnContext();
    if (ctx == nullptr) {
        env->ReleaseStringUTFChars(paramAssetPath, paramPath);
        env->ReleaseStringUTFChars(binAssetPath, binPath);
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "Failed to allocate YoloNcnnContext");
        return 0L;
    }

    // Bind OpenMP worker threads to big cores (Snapdragon 778G 4x Cortex-A78).
    ncnn::set_cpu_powersave(2);

    ctx->net.opt.lightmode = true;
    ctx->net.opt.num_threads = 4;
    ctx->net.opt.use_vulkan_compute = false;
    ctx->net.opt.use_fp16_packed = true;
    ctx->net.opt.use_fp16_storage = true;
    ctx->net.opt.use_fp16_arithmetic = true;
    ctx->net.opt.use_packing_layout = true;

    const int paramRet = ctx->net.load_param(mgr, paramPath);
    const int modelRet = (paramRet == 0) ? ctx->net.load_model(mgr, binPath) : -1;

    env->ReleaseStringUTFChars(paramAssetPath, paramPath);
    env->ReleaseStringUTFChars(binAssetPath, binPath);

    if (paramRet != 0 || modelRet != 0) {
        __android_log_print(
            ANDROID_LOG_ERROR,
            kLogTag,
            "Failed to load YOLO26n NCNN model (paramRet=%d, modelRet=%d)",
            paramRet,
            modelRet
        );
        ctx->net.clear();
        delete ctx;
        return 0L;
    }

    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_visionassist_ai_vision_YoloNcnnNative_nativeDetectRgba(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jobject rgbaBuffer,
    jint width,
    jint height,
    jint rowStride,
    jint rotationDegrees,
    jfloat confThreshold,
    jfloat iouThreshold
) {
    if (handle == 0L || rgbaBuffer == nullptr || width <= 0 || height <= 0 || rowStride < width * 4) {
        return nullptr;
    }

    auto* srcPixels = static_cast<const unsigned char*>(env->GetDirectBufferAddress(rgbaBuffer));
    const jlong capacity = env->GetDirectBufferCapacity(rgbaBuffer);
    const jlong requiredBytes =
        static_cast<jlong>(height - 1) * static_cast<jlong>(rowStride) +
        static_cast<jlong>(width) * 4LL;
    if (srcPixels == nullptr || capacity < requiredBytes) {
        __android_log_print(
            ANDROID_LOG_ERROR,
            kLogTag,
            "Invalid RGBA direct buffer (ptr=%p, capacity=%lld, required=%lld)",
            srcPixels,
            static_cast<long long>(capacity),
            static_cast<long long>(requiredBytes)
        );
        return nullptr;
    }

    auto* ctx = reinterpret_cast<YoloNcnnContext*>(handle);
    std::lock_guard<std::mutex> lock(ctx->mutex);

    const auto startTime = std::chrono::steady_clock::now();

    // 1. Rotate frame upright if CameraX reports a non-zero clockwise rotationDegrees.
    const int normalizedRot = ((rotationDegrees % 360) + 360) % 360;
    const unsigned char* uprightPixels = srcPixels;
    int uprightW = width;
    int uprightH = height;
    int uprightStride = rowStride;

    if (normalizedRot == 90 || normalizedRot == 180 || normalizedRot == 270) {
        if (normalizedRot == 90 || normalizedRot == 270) {
            uprightW = height;
            uprightH = width;
        }
        uprightStride = uprightW * 4;
        const size_t rotatedSize =
            static_cast<size_t>(uprightW) * static_cast<size_t>(uprightH) * 4U;
        if (ctx->rotateBuffer.size() < rotatedSize) {
            ctx->rotateBuffer.resize(rotatedSize);
        }

        // EXIF orientation mapping to rotate clockwise to upright (type 1):
        // 90 deg CW -> type 6, 180 deg -> type 3, 270 deg CW -> type 8.
        const int exifType = (normalizedRot == 90) ? 6 : ((normalizedRot == 180) ? 3 : 8);
        ncnn::kanna_rotate_c4(
            srcPixels,
            width,
            height,
            rowStride,
            ctx->rotateBuffer.data(),
            uprightW,
            uprightH,
            uprightStride,
            exifType
        );
        uprightPixels = ctx->rotateBuffer.data();
    }

    // 2. Letterbox resize RGBA -> RGB into 640x640 with Ultralytics gray padding (114.0f) and 1/255 norm.
    const float scale = std::min(
        static_cast<float>(kModelInputSize) / static_cast<float>(uprightW),
        static_cast<float>(kModelInputSize) / static_cast<float>(uprightH)
    );
    const int resizedW = std::max(
        1,
        std::min(kModelInputSize, static_cast<int>(std::round(uprightW * scale)))
    );
    const int resizedH = std::max(
        1,
        std::min(kModelInputSize, static_cast<int>(std::round(uprightH * scale)))
    );
    const int padW = kModelInputSize - resizedW;
    const int padH = kModelInputSize - resizedH;
    const int padLeft = padW / 2;
    const int padRight = padW - padLeft;
    const int padTop = padH / 2;
    const int padBottom = padH - padTop;

    ncnn::Mat in = ncnn::Mat::from_pixels_resize(
        uprightPixels,
        ncnn::Mat::PIXEL_RGBA2RGB,
        uprightW,
        uprightH,
        uprightStride,
        resizedW,
        resizedH
    );

    ncnn::Mat inPad;
    ncnn::copy_make_border(
        in,
        inPad,
        padTop,
        padBottom,
        padLeft,
        padRight,
        ncnn::BORDER_CONSTANT,
        kLetterboxPadValue
    );

    const float normVals[3] = {1.0f / 255.0f, 1.0f / 255.0f, 1.0f / 255.0f};
    inPad.substract_mean_normalize(nullptr, normVals);

    // 3. Run NCNN inference on verified blobs ("in0" -> "out0").
    ncnn::Extractor ex = ctx->net.create_extractor();
    if (ex.input(kInputBlobName, inPad) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "Failed to bind input blob '%s'", kInputBlobName);
        return nullptr;
    }

    ncnn::Mat out;
    if (ex.extract(kOutputBlobName, out) != 0 || out.empty()) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "Failed to extract output blob '%s'", kOutputBlobName);
        return nullptr;
    }

    // 4. Decode YOLO26n output tensor.
    // Verified layout from model.ncnn.param: out.dims == 2, out.h == 84, out.w == 8400.
    // Rows 0..3: [cx, cy, bw, bh] in 640x640 pixel space (anchor points & strides already applied in graph).
    // Rows 4..83: sigmoid-activated class probabilities for 80 COCO classes.
    std::vector<RawDetection> candidates;
    if (out.dims == 2 && out.h >= kExpectedChannels && out.w > 0) {
        const int numAnchors = out.w;
        const int numClasses = std::min(kNumClasses, out.h - 4);

        const float* cxRow = out.row(0);
        const float* cyRow = out.row(1);
        const float* bwRow = out.row(2);
        const float* bhRow = out.row(3);

        const float* classRows[kNumClasses];
        for (int c = 0; c < numClasses; ++c) {
            classRows[c] = out.row(4 + c);
        }

        const float invUprightW = 1.0f / static_cast<float>(uprightW);
        const float invUprightH = 1.0f / static_cast<float>(uprightH);
        const float invScale = 1.0f / scale;

        for (int i = 0; i < numAnchors; ++i) {
            int bestClass = -1;
            float bestScore = -1.0f;

            for (int c = 0; c < numClasses; ++c) {
                const float score = classRows[c][i];
                if (std::isfinite(score) && score > bestScore) {
                    bestScore = score;
                    bestClass = c;
                }
            }

            if (bestClass < 0 || !std::isfinite(bestScore) || bestScore < confThreshold) {
                continue;
            }

            const float cx = cxRow[i];
            const float cy = cyRow[i];
            const float bw = bwRow[i];
            const float bh = bhRow[i];
            if (!std::isfinite(cx) || !std::isfinite(cy) ||
                !std::isfinite(bw) || !std::isfinite(bh) ||
                bw <= 0.0f || bh <= 0.0f) {
                continue;
            }

            const float x1Pad = cx - bw * 0.5f;
            const float y1Pad = cy - bh * 0.5f;
            const float x2Pad = cx + bw * 0.5f;
            const float y2Pad = cy + bh * 0.5f;

            const float xMin = clamp01((x1Pad - static_cast<float>(padLeft)) * invScale * invUprightW);
            const float yMin = clamp01((y1Pad - static_cast<float>(padTop)) * invScale * invUprightH);
            const float xMax = clamp01((x2Pad - static_cast<float>(padLeft)) * invScale * invUprightW);
            const float yMax = clamp01((y2Pad - static_cast<float>(padTop)) * invScale * invUprightH);

            if (xMax <= xMin || yMax <= yMin) {
                continue;
            }

            candidates.push_back(RawDetection{
                bestClass,
                bestScore,
                xMin,
                yMin,
                xMax,
                yMax
            });
        }
    } else {
        __android_log_print(
            ANDROID_LOG_ERROR,
            kLogTag,
            "Unexpected out0 shape: dims=%d, h=%d, w=%d",
            out.dims,
            out.h,
            out.w
        );
        return nullptr;
    }

    // 5. Class-aware NMS.
    const std::vector<RawDetection> kept = applyClassAwareNms(candidates, iouThreshold);

    const auto endTime = std::chrono::steady_clock::now();
    const float inferenceLatencyMs =
        std::chrono::duration<float, std::milli>(endTime - startTime).count();

    // Pack result: [0] = inferenceLatencyMs, followed by 6 floats per kept detection.
    const jsize resultLength = 1 + static_cast<jsize>(kept.size()) * kFieldsPerDetection;
    std::vector<jfloat> packed(static_cast<size_t>(resultLength));
    packed[0] = inferenceLatencyMs;
    for (size_t i = 0; i < kept.size(); ++i) {
        const size_t base = 1U + i * static_cast<size_t>(kFieldsPerDetection);
        packed[base + 0U] = static_cast<jfloat>(kept[i].classId);
        packed[base + 1U] = kept[i].confidence;
        packed[base + 2U] = kept[i].xMin;
        packed[base + 3U] = kept[i].yMin;
        packed[base + 4U] = kept[i].xMax;
        packed[base + 5U] = kept[i].yMax;
    }

    jfloatArray outputArray = env->NewFloatArray(resultLength);
    if (outputArray == nullptr) {
        return nullptr;
    }
    env->SetFloatArrayRegion(outputArray, 0, resultLength, packed.data());
    return outputArray;
}

extern "C" JNIEXPORT void JNICALL
Java_com_visionassist_ai_vision_YoloNcnnNative_nativeRelease(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle == 0L) {
        return;
    }
    auto* ctx = reinterpret_cast<YoloNcnnContext*>(handle);
    {
        std::lock_guard<std::mutex> lock(ctx->mutex);
        ctx->net.clear();
        ctx->rotateBuffer.clear();
    }
    delete ctx;
}
