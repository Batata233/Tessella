#include <jni.h>

#include <android/log.h>

#include <mutex>
#include <string>
#include <string_view>

#include "tessella/guest_stdio.h"
#include "tessella/log.h"
#if TESSELLA_SELFTEST_IN_APK
#include "tessella/selftest.h"
#endif

namespace {

// A zygote child's stdout goes to /dev/null, so guest printf output is only
// visible in logcat if we copy it there ourselves.
void InstallLogSink() {
    static std::once_flag installed;
    std::call_once(installed, [] {
        tessella::SetStdioSink([](int fd, std::string_view text) {
            tessella::LogText(fd == 2 ? tessella::LogLevel::Error : tessella::LogLevel::Info, "Guest",
                            text);
        });
    });
}

std::string StringOf(JNIEnv* env, jstring value) {
    if (value == nullptr) {
        return {};
    }
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) {
        return {};
    }
    std::string text(chars);
    env->ReleaseStringUTFChars(value, chars);
    return text;
}

}  // namespace

#if TESSELLA_SELFTEST_IN_APK
extern "C" JNIEXPORT jstring JNICALL
Java_dev_tessella_runtime_Native_runSelfTest(JNIEnv* env, jobject /*self*/) {
    InstallLogSink();

    const tessella::SuiteReport jit = tessella::RunJitSelftest();
    const tessella::SuiteReport loader = tessella::RunLoaderSelftest();

    std::string text = jit.text;
    text += "\n";
    text += loader.text;
    text += jit.Ok() && loader.Ok() ? "\nALL OK\n" : "\nFAILURES\n";

    // The shell shows this text, and logcat keeps a copy: a test that only lives
    // on screen cannot be read from a headless run.
    tessella::LogText(tessella::LogLevel::Info, "Tessella", text);

    return env->NewStringUTF(text.c_str());
}
#endif  // TESSELLA_SELFTEST_IN_APK

// The Java side logs through the same pipeline as the runtime, so one file
// holds the launch, the guest's output and the fault that followed. A logger
// per side would interleave two clocks and two formats in one session.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_tessella_runtime_TessellaLog_nativeStart(JNIEnv* env, jobject /*self*/, jstring directory) {
    const std::string path = StringOf(env, directory);
    InstallLogSink();
    return tessella::LogStart(path) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_TessellaLog_nativeWrite(JNIEnv* env, jobject /*self*/, jint level, jstring tag,
                                      jstring message) {
    const std::string text = StringOf(env, message);
    if (text.empty()) {
        return;
    }
    const std::string name = StringOf(env, tag);
    tessella::LogText(static_cast<tessella::LogLevel>(level), name.empty() ? "Java" : name.c_str(),
                    text);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_TessellaLog_nativeFlush(JNIEnv* /*env*/, jobject /*self*/) {
    tessella::LogFlush();
}

// One level for the file and the mirror: the settings screen offers one choice,
// and a reader does not expect the two to disagree after flipping it.
extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_TessellaLog_nativeSetLevel(JNIEnv* /*env*/, jobject /*self*/, jint level) {
    const auto value = static_cast<tessella::LogLevel>(level);
    tessella::LogSetLevels(value, value);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_tessella_runtime_TessellaLog_nativeLevel(JNIEnv* /*env*/, jobject /*self*/) {
    return static_cast<jint>(tessella::LogFileLevel());
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_tessella_runtime_TessellaLog_nativePath(JNIEnv* env, jobject /*self*/) {
    return env->NewStringUTF(tessella::LogFilePath().c_str());
}
