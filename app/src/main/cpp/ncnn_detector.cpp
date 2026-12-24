#include <jni.h>
#include <android/log.h>
#include <android/asset_manager_jni.h>
#include <vector>
#include <algorithm>
#include <cmath>
#include "net.h"

static ncnn::Net yoloModel;

static constexpr int INPUT_SIZE = 640;
static constexpr int NUM_CLASSES = 80;
static constexpr float CONFIDENCE_THRESHOLD = 0.60f;
static constexpr float NMS_THRESHOLD = 0.45f;

static constexpr float CENTER_LEFT = 0.25f;
static constexpr float CENTER_RIGHT = 0.75f;

struct Detection {
    int classId;
    float confidence;
    float x1;
    float y1;
    float x2;
    float y2;
};

// Calculate IoU
static float calculateIoU(
        const Detection& a,
        const Detection& b) {

    float left = std::max(a.x1, b.x1);
    float top = std::max(a.y1, b.y1);
    float right = std::min(a.x2, b.x2);
    float bottom = std::min(a.y2, b.y2);

    float w = std::max(0.0f, right - left);
    float h = std::max(0.0f, bottom - top);

    float intersection = w * h;

    float areaA =
            (a.x2 - a.x1) * (a.y2 - a.y1);

    float areaB =
            (b.x2 - b.x1) * (b.y2 - b.y1);

    float unionArea =
            areaA + areaB - intersection;

    if (unionArea <= 0.0f) {
        return 0.0f;
    }

    return intersection / unionArea;
}

// Remove duplicate bounding boxes
static std::vector<Detection> applyNMS(
        std::vector<Detection> candidates) {

    std::sort(
            candidates.begin(),
            candidates.end(),
            [](const Detection& a,
               const Detection& b) {
                return a.confidence > b.confidence;
            }
    );

    std::vector<Detection> results;

    for (const Detection& candidate : candidates) {

        bool suppressed = false;

        for (const Detection& selected : results) {

            if (candidate.classId == selected.classId &&
                calculateIoU(candidate, selected) >
                NMS_THRESHOLD) {

                suppressed = true;
                break;
            }
        }

        if (!suppressed) {
            results.push_back(candidate);
        }
    }

    return results;
}

// Check CENTER zone
static bool isInCenter(const Detection& detection) {

    float centerX =
            (detection.x1 + detection.x2) / 2.0f;

    float normalizedCenterX =
            centerX / INPUT_SIZE;

    return normalizedCenterX >= CENTER_LEFT &&
           normalizedCenterX <= CENTER_RIGHT;
}

// Native library initialization
extern "C"
JNIEXPORT jint JNICALL
JNI_OnLoad(JavaVM*, void*) {

    __android_log_print(
            ANDROID_LOG_INFO,
            "VisionNative",
            "Native library loaded"
    );

    return JNI_VERSION_1_6;
}

// Load local YOLO model
extern "C"
JNIEXPORT jboolean JNICALL
Java_com_example_visiondetection_MainActivity_loadYoloModel(
        JNIEnv* env,
        jobject,
        jobject assetManager) {

    AAssetManager* manager =
            AAssetManager_fromJava(env, assetManager);

    if (manager == nullptr) {
        return JNI_FALSE;
    }

    yoloModel.clear();

    yoloModel.opt.use_vulkan_compute = false;

    if (yoloModel.load_param(
            manager, "model.ncnn.param") != 0) {

        return JNI_FALSE;
    }

    if (yoloModel.load_model(
            manager, "model.ncnn.bin") != 0) {

        yoloModel.clear();
        return JNI_FALSE;
    }

    __android_log_print(
            ANDROID_LOG_INFO,
            "VisionNative",
            "YOLO26n model loaded successfully"
    );

    return JNI_TRUE;
}

// Optional model test
extern "C"
JNIEXPORT jboolean JNICALL
Java_com_example_visiondetection_MainActivity_testYoloInference(
        JNIEnv*,
        jobject) {

    ncnn::Mat inputImage(
            INPUT_SIZE,
            INPUT_SIZE,
            3
    );

    if (inputImage.empty()) {
        return JNI_FALSE;
    }

    inputImage.fill(0.0f);

    ncnn::Extractor extractor =
            yoloModel.create_extractor();

    if (extractor.input("in0", inputImage) != 0) {
        return JNI_FALSE;
    }

    ncnn::Mat output;

    if (extractor.extract("out0", output) != 0 ||
        output.empty()) {

        return JNI_FALSE;
    }

    __android_log_print(
            ANDROID_LOG_INFO,
            "VisionNative",
            "YOLO26n output: w=%d h=%d c=%d",
            output.w,
            output.h,
            output.c
    );

    return JNI_TRUE;
}

// Live camera detection
extern "C"
JNIEXPORT jfloatArray JNICALL
Java_com_example_visiondetection_MainActivity_detectFrame(
        JNIEnv* env,
        jobject,
        jfloatArray cameraInput) {

    if (cameraInput == nullptr ||
        env->GetArrayLength(cameraInput) !=
        INPUT_SIZE * INPUT_SIZE * 3) {

        return nullptr;
    }

    ncnn::Mat input(INPUT_SIZE, INPUT_SIZE, 3);

    if (input.empty()) {
        return nullptr;
    }

    // Copy RGB channels
    for (int q = 0; q < 3; q++) {

        float* channel = input.channel(q);

        env->GetFloatArrayRegion(
                cameraInput,
                q * INPUT_SIZE * INPUT_SIZE,
                INPUT_SIZE * INPUT_SIZE,
                channel
        );

        if (env->ExceptionCheck()) {
            return nullptr;
        }
    }

    // Run YOLO inference
    ncnn::Extractor extractor =
            yoloModel.create_extractor();

    if (extractor.input("in0", input) != 0) {
        return nullptr;
    }

    ncnn::Mat detectionOutput;

    if (extractor.extract("out0", detectionOutput) != 0 ||
        detectionOutput.empty()) {

        return nullptr;
    }

    // Validate output
    if (detectionOutput.dims != 2 ||
        detectionOutput.w != 8400 ||
        detectionOutput.h != 84) {

        __android_log_print(
                ANDROID_LOG_ERROR,
                "VisionNative",
                "Unexpected YOLO output shape"
        );

        return nullptr;
    }

    std::vector<Detection> candidates;

    const int numPredictions = detectionOutput.w;

    // Decode YOLO predictions
    for (int i = 0; i < numPredictions; i++) {

        float confidence = 0.0f;
        int classId = -1;

        for (int c = 0; c < NUM_CLASSES; c++) {

            float score =
                    detectionOutput.row(4 + c)[i];

            if (std::isfinite(score) &&
                score > confidence) {

                confidence = score;
                classId = c;
            }
        }

        // Confidence filter: 60%
        if (confidence < CONFIDENCE_THRESHOLD ||
            classId < 0) {

            continue;
        }

        float centerX = detectionOutput.row(0)[i];
        float centerY = detectionOutput.row(1)[i];
        float width = detectionOutput.row(2)[i];
        float height = detectionOutput.row(3)[i];

        if (!std::isfinite(centerX) ||
            !std::isfinite(centerY) ||
            !std::isfinite(width) ||
            !std::isfinite(height) ||
            width <= 0.0f ||
            height <= 0.0f) {

            continue;
        }

        Detection d;

        d.classId = classId;
        d.confidence = confidence;

        d.x1 = centerX - width / 2.0f;
        d.y1 = centerY - height / 2.0f;
        d.x2 = centerX + width / 2.0f;
        d.y2 = centerY + height / 2.0f;

        if (!std::isfinite(d.x1) ||
            !std::isfinite(d.y1) ||
            !std::isfinite(d.x2) ||
            !std::isfinite(d.y2)) {

            continue;
        }

        candidates.push_back(d);
    }

    __android_log_print(
            ANDROID_LOG_INFO,
            "VisionNative",
            "Before NMS: %d",
            static_cast<int>(candidates.size())
    );

    std::vector<Detection> finalDetections =
            applyNMS(candidates);

    __android_log_print(
            ANDROID_LOG_INFO,
            "VisionNative",
            "After NMS: %d",
            static_cast<int>(finalDetections.size())
    );

    // Keep CENTER objects only
    std::vector<Detection> centerDetections;

    for (const Detection& d : finalDetections) {

        if (!isInCenter(d)) {
            continue;
        }

        centerDetections.push_back(d);

        __android_log_print(
                ANDROID_LOG_INFO,
                "VisionNative",
                "Class=%d Confidence=%.2f Zone=CENTER Box=[%.1f, %.1f, %.1f, %.1f]",
                d.classId,
                d.confidence,
                d.x1,
                d.y1,
                d.x2,
                d.y2
        );
    }

    __android_log_print(
            ANDROID_LOG_INFO,
            "VisionNative",
            "CENTER objects: %d",
            static_cast<int>(centerDetections.size())
    );

    // Return detection data to Kotlin
    std::vector<jfloat> result;

    for (const Detection& d : centerDetections) {

        result.push_back(
                static_cast<float>(d.classId)
        );

        result.push_back(d.confidence);
        result.push_back(d.x1);
        result.push_back(d.y1);
        result.push_back(d.x2);
        result.push_back(d.y2);
    }

    jfloatArray outputArray =
            env->NewFloatArray(
                    static_cast<jsize>(result.size())
            );

    if (outputArray == nullptr) {
        return nullptr;
    }

    if (!result.empty()) {

        env->SetFloatArrayRegion(
                outputArray,
                0,
                static_cast<jsize>(result.size()),
                result.data()
        );
    }

    return outputArray;
}