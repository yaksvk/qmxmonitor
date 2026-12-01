#include <jni.h>
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <cmath>
#include <atomic>
#include <algorithm>

#define LOG_TAG "QMX_AAudio"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

struct AudioEngine {
    AAudioStream *inputStream = nullptr;
    AAudioStream *outputStream = nullptr;
    std::atomic<bool> running{false};
    std::atomic<float> gainDb{30.0f};
    std::atomic<float> peakDb{-120.0f};
};

static AudioEngine gEngine;

static aaudio_data_callback_result_t audioCallback(
        AAudioStream *stream,
        void *userData,
        void *audioData,
        int32_t numFrames) {

    AudioEngine *engine = static_cast<AudioEngine *>(userData);
    if (!engine || !engine->running.load() || !audioData || !engine->inputStream) {
        return AAUDIO_CALLBACK_RESULT_STOP;
    }

    int16_t *outputBuffer = static_cast<int16_t *>(audioData);

    int16_t inputBuffer[1024];
    int32_t framesToRead = std::min(numFrames, 1024);

    aaudio_result_t framesRead = AAudioStream_read(engine->inputStream, inputBuffer, framesToRead, 0);

    float gain = std::pow(10.0f, engine->gainDb.load() / 20.0f);
    int16_t maxSample = 0;

    if (framesRead > 0) {
        for (int32_t i = 0; i < framesRead; ++i) {
            int16_t s = inputBuffer[i];
            maxSample = std::max(maxSample, static_cast<int16_t>(std::abs(s)));

            float amp = static_cast<float>(s) * gain;
            if (amp > 32767.0f) amp = 32767.0f;
            if (amp < -32768.0f) amp = -32768.0f;
            int16_t outSample = static_cast<int16_t>(amp);

            outputBuffer[i * 2] = outSample;     // L
            outputBuffer[i * 2 + 1] = outSample; // R
        }

        for (int32_t i = framesRead; i < numFrames; ++i) {
            outputBuffer[i * 2] = 0;
            outputBuffer[i * 2 + 1] = 0;
        }
    } else {
        for (int32_t i = 0; i < numFrames * 2; ++i) {
            outputBuffer[i] = 0;
        }
    }

    if (maxSample > 0) {
        float db = 20.0f * std::log10(static_cast<float>(maxSample) / 32768.0f);
        engine->peakDb.store(db);
    } else {
        engine->peakDb.store(-120.0f);
    }

    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static jboolean startNativeAAudioImpl(jint usbDeviceId, jint speakerDeviceId, jint sampleRate, jfloat gainDb) {
    gEngine.running.store(false);
    if (gEngine.outputStream) {
        AAudioStream_close(gEngine.outputStream);
        gEngine.outputStream = nullptr;
    }
    if (gEngine.inputStream) {
        AAudioStream_close(gEngine.inputStream);
        gEngine.inputStream = nullptr;
    }

    gEngine.gainDb.store(gainDb);

    AAudioStreamBuilder *inBuilder = nullptr;
    if (AAudio_createStreamBuilder(&inBuilder) != AAUDIO_OK) return JNI_FALSE;

    if (usbDeviceId > 0) {
        AAudioStreamBuilder_setDeviceId(inBuilder, usbDeviceId);
    }
    AAudioStreamBuilder_setDirection(inBuilder, AAUDIO_DIRECTION_INPUT);
    AAudioStreamBuilder_setSharingMode(inBuilder, AAUDIO_SHARING_MODE_EXCLUSIVE);
    AAudioStreamBuilder_setPerformanceMode(inBuilder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setFormat(inBuilder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setChannelCount(inBuilder, 1);
    AAudioStreamBuilder_setSampleRate(inBuilder, sampleRate);

    aaudio_result_t res = AAudioStreamBuilder_openStream(inBuilder, &gEngine.inputStream);
    AAudioStreamBuilder_delete(inBuilder);

    if (res != AAUDIO_OK || !gEngine.inputStream) {
        LOGE("Failed to open input stream: %d", res);
        return JNI_FALSE;
    }

    AAudioStreamBuilder *outBuilder = nullptr;
    if (AAudio_createStreamBuilder(&outBuilder) != AAUDIO_OK) {
        AAudioStream_close(gEngine.inputStream);
        gEngine.inputStream = nullptr;
        return JNI_FALSE;
    }

    if (speakerDeviceId > 0) {
        AAudioStreamBuilder_setDeviceId(outBuilder, speakerDeviceId);
    }
    AAudioStreamBuilder_setDirection(outBuilder, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setSharingMode(outBuilder, AAUDIO_SHARING_MODE_EXCLUSIVE);
    AAudioStreamBuilder_setPerformanceMode(outBuilder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setUsage(outBuilder, AAUDIO_USAGE_GAME);
    AAudioStreamBuilder_setFormat(outBuilder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setChannelCount(outBuilder, 2);
    AAudioStreamBuilder_setSampleRate(outBuilder, sampleRate);
    AAudioStreamBuilder_setDataCallback(outBuilder, audioCallback, &gEngine);

    res = AAudioStreamBuilder_openStream(outBuilder, &gEngine.outputStream);
    AAudioStreamBuilder_delete(outBuilder);

    if (res != AAUDIO_OK || !gEngine.outputStream) {
        LOGE("Failed to open output stream: %d", res);
        AAudioStream_close(gEngine.inputStream);
        gEngine.inputStream = nullptr;
        return JNI_FALSE;
    }

    int32_t burstSize = AAudioStream_getFramesPerBurst(gEngine.outputStream);
    AAudioStream_setBufferSizeInFrames(gEngine.outputStream, burstSize * 2);

    gEngine.running.store(true);

    res = AAudioStream_requestStart(gEngine.inputStream);
    if (res != AAUDIO_OK) {
        LOGE("Failed to start input stream: %d", res);
    }

    res = AAudioStream_requestStart(gEngine.outputStream);
    if (res != AAUDIO_OK) {
        LOGE("Failed to start output stream: %d", res);
    }

    LOGI("AAudio native low latency streams initialized (burst=%d)", burstSize);
    return JNI_TRUE;
}

static void stopNativeAAudioImpl() {
    gEngine.running.store(false);
    if (gEngine.outputStream) {
        AAudioStream_requestStop(gEngine.outputStream);
        AAudioStream_close(gEngine.outputStream);
        gEngine.outputStream = nullptr;
    }
    if (gEngine.inputStream) {
        AAudioStream_requestStop(gEngine.inputStream);
        AAudioStream_close(gEngine.inputStream);
        gEngine.inputStream = nullptr;
    }
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_example_qmxmonitor_MainActivity_startNativeAAudio(JNIEnv *env, jobject thiz, jint usbDeviceId, jint speakerDeviceId, jint sampleRate, jfloat gainDb) {
    return startNativeAAudioImpl(usbDeviceId, speakerDeviceId, sampleRate, gainDb);
}

JNIEXPORT void JNICALL
Java_com_example_qmxmonitor_MainActivity_stopNativeAAudio(JNIEnv *env, jobject thiz) {
    stopNativeAAudioImpl();
}

JNIEXPORT void JNICALL
Java_com_example_qmxmonitor_MainActivity_setNativeGainDb(JNIEnv *env, jobject thiz, jfloat gainDb) {
    gEngine.gainDb.store(gainDb);
}

JNIEXPORT jfloat JNICALL
Java_com_example_qmxmonitor_MainActivity_getNativePeakDb(JNIEnv *env, jobject thiz) {
    return gEngine.peakDb.load();
}

JNIEXPORT jboolean JNICALL
Java_com_example_qmxmonitor_AudioMonitoringService_startNativeAAudio(JNIEnv *env, jobject thiz, jint usbDeviceId, jint speakerDeviceId, jint sampleRate, jfloat gainDb) {
    return startNativeAAudioImpl(usbDeviceId, speakerDeviceId, sampleRate, gainDb);
}

JNIEXPORT void JNICALL
Java_com_example_qmxmonitor_AudioMonitoringService_stopNativeAAudio(JNIEnv *env, jobject thiz) {
    stopNativeAAudioImpl();
}

JNIEXPORT void JNICALL
Java_com_example_qmxmonitor_AudioMonitoringService_setNativeGainDb(JNIEnv *env, jobject thiz, jfloat gainDb) {
    gEngine.gainDb.store(gainDb);
}

JNIEXPORT jfloat JNICALL
Java_com_example_qmxmonitor_AudioMonitoringService_getNativePeakDb(JNIEnv *env, jobject thiz) {
    return gEngine.peakDb.load();
}

}
