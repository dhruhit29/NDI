// HPCC TV - NDI receiver.
//
// Finds an NDI source whose name contains a pattern (e.g. "ATEM Program"),
// receives it with an NDI frame-sync (which keeps audio and video clocked and
// handles reconnects), draws the picture straight into the Android Surface and
// plays the sound through AAudio.
//
// Uses the NDI SDK for Android (libndi.so + Processing.NDI.Lib.h). The SDK is
// downloaded by the build (see firetv/scripts/fetch-ndi-sdk.sh); it is not kept
// in this repository.

#include <jni.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <aaudio/AAudio.h>

#include <Processing.NDI.Lib.h>

#include <atomic>
#include <chrono>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>
#include <algorithm>
#include <cctype>

#define LOG_TAG "HpccNdi"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int kSampleRate = 48000;
constexpr int kChannels = 2;

int64_t nowMs() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

std::string lower(std::string s) {
    std::transform(s.begin(), s.end(), s.begin(), [](unsigned char c) { return std::tolower(c); });
    return s;
}

bool gNdiReady = false;

class Receiver {
public:
    Receiver(ANativeWindow* window, std::string pattern, std::string extraIps)
        : window_(window), pattern_(lower(std::move(pattern))), extraIps_(std::move(extraIps)) {}

    ~Receiver() { stop(); }

    void start() {
        NDIlib_find_create_t findCfg{};
        findCfg.show_local_sources = true;
        findCfg.p_groups = nullptr;
        findCfg.p_extra_ips = extraIps_.empty() ? nullptr : extraIps_.c_str();
        finder_ = NDIlib_find_create_v2(&findCfg);

        NDIlib_recv_create_v3_t recvCfg{};
        recvCfg.color_format = NDIlib_recv_color_format_RGBX_RGBA;
        recvCfg.bandwidth = NDIlib_recv_bandwidth_highest;
        recvCfg.allow_video_fields = false;
        recvCfg.p_ndi_recv_name = "HPCC TV";
        recv_ = NDIlib_recv_create_v3(&recvCfg);
        if (recv_) framesync_ = NDIlib_framesync_create(recv_);

        openAudio();
        running_ = true;
        thread_ = std::thread([this] { loop(); });
    }

    void stop() {
        if (!running_.exchange(false)) return;
        if (thread_.joinable()) thread_.join();
        closeAudio();
        if (framesync_) { NDIlib_framesync_destroy(framesync_); framesync_ = nullptr; }
        if (recv_) { NDIlib_recv_destroy(recv_); recv_ = nullptr; }
        if (finder_) { NDIlib_find_destroy(finder_); finder_ = nullptr; }
        if (window_) { ANativeWindow_release(window_); window_ = nullptr; }
    }

    // Stats as "key=value" lines for the Kotlin side.
    std::string stats() {
        std::lock_guard<std::mutex> lock(statsMutex_);
        int64_t totalVideo = 0, droppedVideo = 0;
        int connections = 0;
        if (recv_) {
            NDIlib_recv_performance_t total{}, dropped{};
            NDIlib_recv_get_performance(recv_, &total, &dropped);
            totalVideo = total.video_frames;
            droppedVideo = dropped.video_frames;
            connections = NDIlib_recv_get_no_connections(recv_);
        }
        std::string s;
        s += "source=" + connectedName_ + "\n";
        s += "sources=" + std::to_string(sourceCount_) + "\n";
        s += "connections=" + std::to_string(connections) + "\n";
        s += "width=" + std::to_string(width_) + "\n";
        s += "height=" + std::to_string(height_) + "\n";
        s += "srcfps=" + std::to_string(srcFps_) + "\n";
        s += "fps=" + std::to_string(shownFps_) + "\n";
        s += "shown=" + std::to_string(framesShown_) + "\n";
        s += "received=" + std::to_string(totalVideo) + "\n";
        s += "dropped=" + std::to_string(droppedVideo) + "\n";
        s += "lastframe_ms=" + std::to_string(lastFrameAt_ ? nowMs() - lastFrameAt_ : -1) + "\n";
        s += "audio=" + std::string(audio_ ? "on" : "off") + "\n";
        return s;
    }

private:
    void loop() {
        int64_t lastFind = 0;
        int64_t fpsWindowStart = nowMs();
        int fpsFrames = 0;
        int64_t lastTimestamp = -1;

        while (running_) {
            int64_t now = nowMs();

            // (Re)connect: when nothing has arrived for a while, look for the source.
            bool stale = lastFrameAt_ == 0 || now - lastFrameAt_ > 3000;
            if (stale && now - lastFind > 1000) {
                lastFind = now;
                findAndConnect();
            }

            if (framesync_) {
                NDIlib_video_frame_v2_t v{};
                NDIlib_framesync_capture_video(framesync_, &v, NDIlib_frame_format_type_progressive);
                if (v.p_data && v.xres > 0 && v.yres > 0 && v.timestamp != lastTimestamp) {
                    lastTimestamp = v.timestamp;
                    draw(v);
                    lastFrameAt_ = now;
                    framesShown_++;
                    fpsFrames++;
                    {
                        std::lock_guard<std::mutex> lock(statsMutex_);
                        width_ = v.xres;
                        height_ = v.yres;
                        srcFps_ = v.frame_rate_D ? v.frame_rate_N / v.frame_rate_D : 0;
                    }
                }
                NDIlib_framesync_free_video(framesync_, &v);
            }

            if (audioBroken_.exchange(false)) {
                closeAudio();
                openAudio();
            }

            if (now - fpsWindowStart >= 1000) {
                shownFps_ = fpsFrames;
                fpsFrames = 0;
                fpsWindowStart = now;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(5));
        }
    }

    void findAndConnect() {
        if (!finder_ || !recv_) return;
        uint32_t n = 0;
        const NDIlib_source_t* sources = NDIlib_find_get_current_sources(finder_, &n);
        sourceCount_ = static_cast<int>(n);
        for (uint32_t i = 0; i < n; i++) {
            const char* name = sources[i].p_ndi_name;
            if (!name) continue;
            if (pattern_.empty() || lower(name).find(pattern_) != std::string::npos) {
                if (connectedName_ != name || lastFrameAt_ == 0 || nowMs() - lastFrameAt_ > 6000) {
                    LOGI("Connecting to %s", name);
                    NDIlib_recv_connect(recv_, &sources[i]);
                    std::lock_guard<std::mutex> lock(statsMutex_);
                    connectedName_ = name;
                }
                return;
            }
        }
    }

    void draw(const NDIlib_video_frame_v2_t& v) {
        if (!window_) return;
        if (v.FourCC != NDIlib_FourCC_video_type_RGBX && v.FourCC != NDIlib_FourCC_video_type_RGBA) return;
        if (v.xres != bufW_ || v.yres != bufH_) {
            ANativeWindow_setBuffersGeometry(window_, v.xres, v.yres, WINDOW_FORMAT_RGBX_8888);
            bufW_ = v.xres;
            bufH_ = v.yres;
        }
        ANativeWindow_Buffer buf;
        if (ANativeWindow_lock(window_, &buf, nullptr) != 0) return;
        const int rowBytes = v.xres * 4;
        const int srcStride = v.line_stride_in_bytes > 0 ? v.line_stride_in_bytes : rowBytes;
        auto* dst = static_cast<uint8_t*>(buf.bits);
        const uint8_t* src = v.p_data;
        const int rows = std::min(v.yres, buf.height);
        const int copy = std::min(rowBytes, buf.width * 4);
        for (int y = 0; y < rows; y++) {
            std::memcpy(dst + static_cast<size_t>(y) * buf.stride * 4, src + static_cast<size_t>(y) * srcStride, copy);
        }
        ANativeWindow_unlockAndPost(window_);
    }

    // ---- Audio: AAudio pulls clocked audio from the frame-sync. ----

    static aaudio_data_callback_result_t audioCallback(AAudioStream*, void* user, void* audioData, int32_t numFrames) {
        auto* self = static_cast<Receiver*>(user);
        auto* out = static_cast<float*>(audioData);
        std::memset(out, 0, sizeof(float) * numFrames * kChannels);
        NDIlib_framesync_instance_t fs = self->framesync_;
        if (!fs) return AAUDIO_CALLBACK_RESULT_CONTINUE;
        NDIlib_audio_frame_v2_t a{};
        NDIlib_framesync_capture_audio(fs, &a, kSampleRate, kChannels, numFrames);
        if (a.p_data && a.no_samples > 0 && a.no_channels > 0) {
            const int frames = std::min(a.no_samples, numFrames);
            const int stride = a.channel_stride_in_bytes / static_cast<int>(sizeof(float));
            for (int c = 0; c < kChannels; c++) {
                const int srcCh = std::min(c, a.no_channels - 1); // mono -> both sides
                const float* src = a.p_data + static_cast<size_t>(srcCh) * stride;
                for (int i = 0; i < frames; i++) out[i * kChannels + c] = src[i];
            }
        }
        NDIlib_framesync_free_audio(fs, &a);
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    static void audioErrorCallback(AAudioStream*, void* user, aaudio_result_t error) {
        LOGW("Audio stream error %d (output changed?)", error);
        static_cast<Receiver*>(user)->audioBroken_ = true;
    }

    void openAudio() {
        AAudioStreamBuilder* b = nullptr;
        if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) return;
        AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT);
        AAudioStreamBuilder_setChannelCount(b, kChannels);
        AAudioStreamBuilder_setSampleRate(b, kSampleRate);
        AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_NONE);
        AAudioStreamBuilder_setDataCallback(b, &Receiver::audioCallback, this);
        AAudioStreamBuilder_setErrorCallback(b, &Receiver::audioErrorCallback, this);
        if (AAudioStreamBuilder_openStream(b, &audio_) != AAUDIO_OK) audio_ = nullptr;
        AAudioStreamBuilder_delete(b);
        if (audio_) AAudioStream_requestStart(audio_);
    }

    void closeAudio() {
        if (audio_) {
            AAudioStream_requestStop(audio_);
            AAudioStream_close(audio_);
            audio_ = nullptr;
        }
    }

    ANativeWindow* window_;
    std::string pattern_;
    std::string extraIps_;
    NDIlib_find_instance_t finder_ = nullptr;
    NDIlib_recv_instance_t recv_ = nullptr;
    NDIlib_framesync_instance_t framesync_ = nullptr;
    AAudioStream* audio_ = nullptr;
    std::atomic<bool> audioBroken_{false};
    std::atomic<bool> running_{false};
    std::thread thread_;

    int bufW_ = 0, bufH_ = 0;
    std::mutex statsMutex_;
    std::string connectedName_;
    std::atomic<int> sourceCount_{0};
    int width_ = 0, height_ = 0, srcFps_ = 0;
    std::atomic<int> shownFps_{0};
    std::atomic<int64_t> framesShown_{0};
    std::atomic<int64_t> lastFrameAt_{0};
};

std::mutex gMutex;
Receiver* gReceiver = nullptr;

std::string jstr(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_org_mandir_tvreceiver_NdiReceiver_nativeInit(JNIEnv*, jclass) {
    if (!gNdiReady) gNdiReady = NDIlib_initialize();
    if (!gNdiReady) LOGW("NDIlib_initialize failed (CPU not supported?)");
    return gNdiReady ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_org_mandir_tvreceiver_NdiReceiver_nativeVersion(JNIEnv* env, jclass) {
    const char* v = NDIlib_version();
    return env->NewStringUTF(v ? v : "");
}

JNIEXPORT void JNICALL
Java_org_mandir_tvreceiver_NdiReceiver_nativeStart(JNIEnv* env, jclass, jobject surface, jstring pattern, jstring extraIps) {
    std::lock_guard<std::mutex> lock(gMutex);
    if (gReceiver) { delete gReceiver; gReceiver = nullptr; }
    if (!gNdiReady) return;
    ANativeWindow* window = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    gReceiver = new Receiver(window, jstr(env, pattern), jstr(env, extraIps));
    gReceiver->start();
}

JNIEXPORT void JNICALL
Java_org_mandir_tvreceiver_NdiReceiver_nativeStop(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(gMutex);
    if (gReceiver) { delete gReceiver; gReceiver = nullptr; }
}

JNIEXPORT jstring JNICALL
Java_org_mandir_tvreceiver_NdiReceiver_nativeStats(JNIEnv* env, jclass) {
    std::lock_guard<std::mutex> lock(gMutex);
    std::string s = gReceiver ? gReceiver->stats() : std::string();
    return env->NewStringUTF(s.c_str());
}

} // extern "C"
