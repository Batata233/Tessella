#include <jni.h>

#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <android/native_activity.h>
#include <android/native_window_jni.h>

#include "tessella/guest_properties.h"
#include "tessella/tessella_cheats.h"
#include "tessella/tessella_tweaks.h"
#include "tessella/log.h"

#include <dirent.h>
#include <dlfcn.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <exception>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <thread>
#include <utility>
#include <vector>

#include "tessella/guest_arena.h"
#include "tessella/guest_container.h"
#include "tessella/dynamic_loader.h"
#include "tessella/guest_input.h"
#include "tessella/guest_stdio.h"
#include "tessella/handles.h"
#include "tessella/hle.h"
#include "tessella/image_enhance.h"
#include "tessella/jni_bridge.h"

namespace {

std::mutex g_mutex;
std::unique_ptr<tessella::GuestContainer> g_container;

// Whether the archive's native world is up. A touch can only arrive once its
// window exists, and the flag keeps the UI thread out of the container's mutex:
// a lifecycle callback may be running guest code on another thread, and the
// finger must not wait for it.
std::atomic<bool> g_input_live{false};

// The first touch of a launch: a report then says whether the window received
// one at all and in which pixels the archive sees it, which is the first thing
// to check when a title ignores the screen.
std::atomic<bool> g_first_touch{true};

// A zygote child's standard streams go to /dev/null, so guest printf output is
// only visible in logcat if we copy it there ourselves. The sink is installed
// here rather than in the launch path because every guest write goes through it.
void InstallLogSink() {
    static std::once_flag installed;
    std::call_once(installed, [] {
        tessella::SetStdioSink([](int fd, std::string_view text) {
            tessella::LogText(fd == 2 ? tessella::LogLevel::Error : tessella::LogLevel::Info, "Guest",
                            text);
        });
    });
}
std::string g_archive;
std::string g_cache;
std::string g_loaded;
std::string g_last_report;

// The class loader the libraries' natives are bound to. A different one means a
// new launch: a fresh DexClassLoader defines the archive's classes again, and
// the libraries have to bind their natives to those classes.
jobject g_bound_loader = nullptr;

// logcat splits on newlines anyway; doing it here keeps one guest line per
// record instead of one giant blob.
void LogLines(const std::string& text) {
    TESSELLA_LOG_TEXT(tessella::LogLevel::Info, "Tessella", text);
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

// Maps every ARMv7 library of the archive once. A second visit would map a
// second copy and run its initializers again.
std::string EnsureLoaded(JNIEnv* env, jobject loader, const std::string& apk,
                         const std::string& cache, std::uint32_t target_sdk,
                         const std::string& data_root, const std::string& obb_root,
                         const std::string& package_name, const std::string& shared_root) {
    if (g_container && apk == g_loaded) {
        return g_last_report;
    }
    if (!g_container) {
        g_container = std::make_unique<tessella::GuestContainer>();
    }
    // Before Start: the kernel's path mapper and the native activity's paths are
    // built from these, and neither is rebuilt once the guest is up.
    g_container->SetGuestStorage(data_root, obb_root, package_name, shared_root);
    std::string error;
    std::string text;
    try {
        if (!g_container->Start(&error)) {
            text = "error: " + error + "\n";
        } else {
            // The load below runs every library's JNI_OnLoad, and an entry may
            // look up the archive's own classes through JNI: GT Racing 2's
            // engine asks for GLUtils.SUtils and Unity's proxy for NativeLoader,
            // and a null answer makes one quit and the other abort. The bridge
            // resolves those names through the archive's class loader, so the
            // loader is bound here — before the entries run — instead of waiting
            // for registerNatives, which the launch only reaches afterwards.
            // Nothing is mapped yet, so this binds the loader alone; the report
            // of the real pass comes from registerNatives below.
            if (loader != nullptr) {
                g_container->Jni().RegisterExports(env, loader);
            }
            text = g_container->LoadApk(apk, cache, target_sdk, &error);
            g_loaded = error.empty() ? apk : std::string();
        }
    } catch (const std::exception& failure) {
        text = std::string("error: ") + failure.what() + "\n";
    }
    g_last_report = text;
    LogLines(text);
    return text;
}

}  // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_dev_tessella_runtime_GuestNatives_loadArchive(JNIEnv* env, jobject /*self*/, jstring apk_path,
                                         jstring cache_dir, jint target_sdk, jstring data_root,
                                         jstring obb_root, jstring package_name,
                                         jstring shared_root, jobject loader) {
    const std::string apk = StringOf(env, apk_path);
    const std::string cache = StringOf(env, cache_dir);
    if (apk.empty()) {
        return env->NewStringUTF("error: missing APK path\n");
    }

    InstallLogSink();
    // Before the libraries are mapped: an initializer may find the VM through
    // JNI_GetCreatedJavaVMs and make env calls while its library is loaded.
    tessella::UseHostVm(env);

    const std::lock_guard lock(g_mutex);
    g_archive = apk;
    g_cache = cache;
    const std::string text = EnsureLoaded(
        env, loader, apk, cache, static_cast<std::uint32_t>(target_sdk < 0 ? 0 : target_sdk),
        StringOf(env, data_root), StringOf(env, obb_root), StringOf(env, package_name),
        StringOf(env, shared_root));
    // Mapping the libraries runs their initializers, which are guest code: a
    // throwable they left pending would abort CheckJNI on the call below.
    if (g_container) {
        g_container->Jni().DropGuestException("before the native entry point returned");
    }
    return env->NewStringUTF(text.c_str());
}

// Services an archive asks the container not to run: one library name (a
// substring of the image's path, e.g. "libguard") per line. See
// JniBridge::SilenceLibraries for why a container would take such a request.
// A platform method that reflection refuses as hidden API, for the few the
// container must call the way the platform itself would (the Pre/Post
// lifecycle dispatchers of Activity). ART decides hidden-API access by the
// calling class, and a JNI lookup from a thread with no Java frame on it has
// none: ART treats it as trusted. The method is looked up from such a thread
// and handed back as an ordinary reflected Method. Null when it does not exist.
namespace {

jobject LookupPlatformMember(JNIEnv* env, jclass type, jstring name, jstring signature,
                             bool is_field, bool is_static) {
    JavaVM* vm = nullptr;
    if (type == nullptr || name == nullptr || signature == nullptr || env->GetJavaVM(&vm) != JNI_OK) {
        return nullptr;
    }
    const std::string member_name = StringOf(env, name);
    const std::string member_signature = StringOf(env, signature);
    const jclass global_type = static_cast<jclass>(env->NewGlobalRef(type));
    if (global_type == nullptr) {
        return nullptr;
    }
    jobject found = nullptr;
    std::thread([&] {
        JNIEnv* thread_env = nullptr;
        JavaVMAttachArgs args{JNI_VERSION_1_6, "tessella-platform", nullptr};
        if (vm->AttachCurrentThread(&thread_env, &args) != JNI_OK) {
            return;
        }
        jobject reflected = nullptr;
        if (is_field) {
            const jfieldID field =
                is_static ? thread_env->GetStaticFieldID(global_type, member_name.c_str(),
                                                         member_signature.c_str())
                          : thread_env->GetFieldID(global_type, member_name.c_str(),
                                                   member_signature.c_str());
            if (field == nullptr) {
                thread_env->ExceptionClear();
            } else {
                reflected = thread_env->ToReflectedField(global_type, field,
                                                         is_static ? JNI_TRUE : JNI_FALSE);
            }
        } else {
            const jmethodID method =
                is_static ? thread_env->GetStaticMethodID(global_type, member_name.c_str(),
                                                          member_signature.c_str())
                          : thread_env->GetMethodID(global_type, member_name.c_str(),
                                                    member_signature.c_str());
            if (method == nullptr) {
                thread_env->ExceptionClear();
            } else {
                reflected = thread_env->ToReflectedMethod(global_type, method,
                                                          is_static ? JNI_TRUE : JNI_FALSE);
            }
        }
        if (reflected != nullptr) {
            found = thread_env->NewGlobalRef(reflected);
            thread_env->DeleteLocalRef(reflected);
        }
        thread_env->ExceptionClear();
        vm->DetachCurrentThread();
    }).join();
    env->DeleteGlobalRef(global_type);
    if (found == nullptr) {
        return nullptr;
    }
    jobject local = env->NewLocalRef(found);
    env->DeleteGlobalRef(found);
    return local;
}

}  // namespace

extern "C" JNIEXPORT jobject JNICALL
Java_dev_tessella_runtime_GuestNatives_platformMethod(JNIEnv* env, jobject /*self*/, jclass type,
                                            jstring name, jstring signature) {
    return LookupPlatformMember(env, type, name, signature, false, false);
}

extern "C" JNIEXPORT jobject JNICALL
Java_dev_tessella_runtime_GuestNatives_platformStaticMethod(JNIEnv* env, jobject /*self*/,
                                                            jclass type, jstring name,
                                                            jstring signature) {
    return LookupPlatformMember(env, type, name, signature, false, true);
}

extern "C" JNIEXPORT jobject JNICALL
Java_dev_tessella_runtime_GuestNatives_platformField(JNIEnv* env, jobject /*self*/, jclass type,
                                                     jstring name, jstring signature) {
    return LookupPlatformMember(env, type, name, signature, true, false);
}

extern "C" JNIEXPORT jobject JNICALL
Java_dev_tessella_runtime_GuestNatives_platformStaticField(JNIEnv* env, jobject /*self*/,
                                                           jclass type, jstring name,
                                                           jstring signature) {
    return LookupPlatformMember(env, type, name, signature, true, true);
}

extern "C" JNIEXPORT jobject JNICALL
Java_dev_tessella_runtime_GuestNatives_platformConstructor(JNIEnv* env, jobject /*self*/,
                                                           jclass type, jstring signature) {
    jstring init_name = env->NewStringUTF("<init>");
    if (init_name == nullptr) {
        return nullptr;
    }
    jobject result = LookupPlatformMember(env, type, init_name, signature, false, false);
    env->DeleteLocalRef(init_name);
    return result;
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_tessella_runtime_GuestNatives_silence(JNIEnv* env, jobject /*self*/, jstring libraries) {
    if (g_container == nullptr) {
        return env->NewStringUTF("silence: nothing loaded\n");
    }
    std::vector<std::string> names;
    const std::string text = StringOf(env, libraries);
    std::size_t start = 0;
    while (start < text.size()) {
        std::size_t end = text.find('\n', start);
        if (end == std::string::npos) {
            end = text.size();
        }
        std::size_t first = text.find_first_not_of(" \t\r", start);
        if (first != std::string::npos && first < end) {
            const std::size_t last = text.find_last_not_of(" \t\r", end - 1);
            names.push_back(text.substr(first, last - first + 1));
        }
        start = end + 1;
    }
    const std::string report = g_container->Jni().SilenceLibraries(names);
    g_container->Jni().DropGuestException("before the native entry point returned");
    return env->NewStringUTF(report.c_str());
}

// Binds the archive's Java_* entry points to its classes. The guest loader is
// the one that defines them, so it is the oracle for class lookup as well.
extern "C" JNIEXPORT jstring JNICALL
Java_dev_tessella_runtime_GuestNatives_registerNatives(JNIEnv* env, jobject /*self*/, jobject loader) {
    const std::lock_guard lock(g_mutex);
    if (!g_container) {
        return env->NewStringUTF("natives: nothing loaded\n");
    }
    std::string text;
    try {
        // A relaunch in this process defines the archive's classes again with a
        // new class loader, while the libraries are the same mapped images. Their
        // JNI_OnLoad entries were consumed by the previous launch, so they are
        // put back before the new classes are bound: the entry registers the
        // natives of the class it finds through the loader in use.
        if (g_bound_loader != nullptr && !env->IsSameObject(g_bound_loader, loader)) {
            g_container->RearmOnLoad();
        }
        const auto started = std::chrono::steady_clock::now();
        text = g_container->Jni().RegisterExports(env, loader);
        const auto registered = std::chrono::steady_clock::now();
        TESSELLA_LOG_INFO("Tessella", "startup: natives registered at %lld ms",
            static_cast<long long>(
                std::chrono::duration_cast<std::chrono::milliseconds>(registered - started).count()));
        if (g_bound_loader != nullptr) {
            env->DeleteGlobalRef(g_bound_loader);
        }
        g_bound_loader = env->NewGlobalRef(loader);
    } catch (const std::exception& failure) {
        text = std::string("natives: error: ") + failure.what() + "\n";
    }
    // The archive's own JNI_OnLoad runs when its Java side loads the library,
    // through libraryLoaded below: the platform calls it at that point too.
    if (g_container) {
        g_container->Jni().DropGuestException("before the native entry point returned");
    }
    LogLines(text);
    return env->NewStringUTF(text.c_str());
}

// The archive's Java side has just called System.loadLibrary, which is where
// the platform runs the library's JNI_OnLoad: the entry reads Java state that
// the caller has set up by then (Unity's proxy asks UnityPlayer.currentActivity
// for the archive's own path). The images are already mapped by the container,
// so only the entry is left to run.
//
// This method is reached from inside a guest Java call that may already hold
// g_mutex (an Activity constructor runs under the lifecycle entry), so it must
// not take that mutex. It runs under java.lang.Runtime's monitor, as
// loadFromPath does (findLibrary takes it, like Runtime.loadLibrary0): loads go
// one at a time under the platform's own lock, with no second lock to take in
// the other order, and a JNI_OnLoad that loads another library re-enters it.
// Answers the version the archive returned, or -1 when the library has no
// pending entry (no JNI_OnLoad, or it already ran).
extern "C" JNIEXPORT jint JNICALL
Java_dev_tessella_runtime_GuestNatives_libraryLoaded(JNIEnv* env, jobject /*self*/, jstring library) {
    tessella::GuestContainer* container = g_container.get();
    if (container == nullptr) {
        return -1;
    }
    const std::string name = StringOf(env, library);
    // A library the launch left closed (TakeDeferredLibrary) is opened now, the
    // moment the platform would open it; its entry points are bound below.
    const std::string deferred = container->TakeDeferredLibrary(name);
    if (!deferred.empty()) {
        std::string reason;
        if (container->LoadGuestLibrary(deferred, &reason) != tessella::GuestContainer::LoadResult::Loaded) {
            TESSELLA_LOG_WARN("Tessella", "deferred load of %s failed: %s", deferred.c_str(), reason.c_str());
            jclass error = env->FindClass("java/lang/UnsatisfiedLinkError");
            if (error != nullptr) {
                env->ThrowNew(error, (deferred + ": " + reason).c_str());
                env->DeleteLocalRef(error);
            }
            return 0;
        }
        TESSELLA_LOG_INFO("Tessella", "deferred load: %s", deferred.c_str());
    }
    // The launch bound every library's Java_* entry points, so of two that
    // export one name the later one has it; ART looks it up only from the
    // libraries loaded this way.
    LogLines(container->Jni().BindSharedExports(env, name));
    std::uint32_t version = 0;
    const bool had_entry = container->CallOnLoad(deferred.empty() ? name : deferred, &version);
    const bool ok_version = static_cast<std::int32_t>(version) > 0;
    if (!deferred.empty() && g_bound_loader != nullptr && (!had_entry || ok_version)) {
        LogLines(container->Jni().RegisterExports(env, g_bound_loader));
        container->Jni().DropGuestException("after a deferred archive library");
    }
    if (!had_entry) {
        return -1;
    }
    TESSELLA_LOG_INFO("Tessella", "JNI_OnLoad: %s=0x%08x", name.c_str(), version);
    if (!ok_version) {
        // The platform fails System.loadLibrary when the entry refuses, and the
        // archive's own catch decides what to do with that.
        jclass error = env->FindClass("java/lang/UnsatisfiedLinkError");
        if (error != nullptr) {
            const std::string message = "JNI_OnLoad failed in " + name;
            env->ThrowNew(error, message.c_str());
            env->DeleteLocalRef(error);
        }
        return 0;
    }
    return static_cast<jint>(version);
}

// The Gameloft DRM offline compatibility switch (see the app's GuestLicense
// and the loader's SetLicenseCompatPatches): the archive's license answer
// arrives from the container's own settings before its libraries are mapped,
// and the loader applies the patches while it maps them.
extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_licenseCompatPatches(JNIEnv* /*env*/, jobject /*self*/,
                                                  jboolean enabled) {
    tessella::SetLicenseCompatPatches(enabled != JNI_FALSE);
}

// True when the loader patched an installer native start gate while mapping
// the archive's libraries; only then is running the guest's nativeStart as an
// allocation safe (an unpatched gate exits the process offline).
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_tessella_runtime_GuestNatives_licenseNativeStartPatched(JNIEnv* /*env*/,
                                                       jobject /*self*/) {
    return tessella::LicenseNativeStartPatched() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_tessella_runtime_GuestNatives_ensureAndroidOsInitialized(JNIEnv* /*env*/,
                                                                  jobject /*self*/) {
    tessella::GuestContainer* container = g_container.get();
    if (container == nullptr) {
        return JNI_FALSE;
    }
    return container->EnsureAndroidOsInitialized() ? JNI_TRUE : JNI_FALSE;
}

// System.load for guest code. A protector unpacks its stub into the
// application's data directory and loads it by absolute path; this process's
// linker cannot map an ARMv7 image, so the guest's own linker maps it here and
// the platform's System.load never sees it. Reached from a guest Java call that
// may already hold g_mutex (an Activity constructor runs under the lifecycle
// entry), so it must not take that mutex, exactly like libraryLoaded; it runs
// under java.lang.Runtime's monitor (GuestNatives.load, like Runtime.load0).
//
// Answers null when the guest's linker took the file, an empty string when the
// file is not an ARMv7 image and the platform should answer instead, and the
// linker's reason otherwise.
extern "C" JNIEXPORT jstring JNICALL
Java_dev_tessella_runtime_GuestNatives_loadFromPath(JNIEnv* env, jobject /*self*/, jstring path) {
    tessella::GuestContainer* container = g_container.get();
    if (container == nullptr) {
        return env->NewStringUTF("no guest world");
    }
    const std::string file = StringOf(env, path);
    std::string reason;
    const tessella::GuestContainer::LoadResult result = container->LoadGuestLibrary(file, &reason);
    if (result == tessella::GuestContainer::LoadResult::NotGuestImage) {
        // The Java side lets the platform's System.load speak: it names the
        // file's own problem (a 64-bit image, a missing file) better than the
        // container can.
        return env->NewStringUTF("");
    }
    if (result == tessella::GuestContainer::LoadResult::Failed) {
        return env->NewStringUTF(reason.c_str());
    }
    // A library loaded this way counts for the Java_* names two libraries
    // export, as libraryLoaded's do, and they are bound before its JNI_OnLoad.
    LogLines(container->Jni().BindSharedExports(env, file));
    // The platform runs JNI_OnLoad as part of System.load; the entry binds the
    // library's natives to the classes of the loader in use.
    std::uint32_t version = 0;
    if (container->CallOnLoad(file, &version)) {
        TESSELLA_LOG_INFO("Tessella", "JNI_OnLoad: %s=0x%08x", file.c_str(), version);
        if (static_cast<std::int32_t>(version) <= 0) {
            jclass error = env->FindClass("java/lang/UnsatisfiedLinkError");
            if (error != nullptr) {
                const std::string message = "JNI_OnLoad failed in " + file;
                env->ThrowNew(error, message.c_str());
                env->DeleteLocalRef(error);
            }
            return nullptr;
        }
    }
    // The image's Java_* entry points are in the container's list now; bind
    // them, and everything the classes of this loader already answered for, the
    // same way the launch binds an archive library.
    if (g_bound_loader != nullptr) {
        const std::string text = container->Jni().RegisterExports(env, g_bound_loader);
        LogLines(text);
    }
    container->Jni().DropGuestException("after a library the archive loaded at run time");
    return nullptr;
}

namespace {

// A 64-bit archive: the platform's own core runs its image, and the container
// only supplies what the framework would have handed it. Its pointers are this
// process's, eight bytes wide, so unlike the guest's ANativeActivity they are
// host memory and every field can be read directly.
struct HostImage {
    std::string library;
    std::string internal_path;
    std::string external_path;
    std::string obb_path;
    int sdk = 24;
    jobject assets = nullptr;
    jobject clazz = nullptr;
    ANativeActivity* activity = nullptr;
    ANativeActivityCallbacks* callbacks = nullptr;
    ANativeWindow* window = nullptr;
};

HostImage g_host;

// The vendor library's platform half is initialised on a thread the archive
// starts (see StartHostImage), so the handles and the answer it produces are
// shared between that thread and this file's entry points. Written once, before
// any archive code runs.
std::vector<void*> g_nvsi_handles;
std::atomic<int> g_nvsi_status{-1};

// Opens the archive's other 64-bit images before the entry point's own.
//
// libwitness lists libnvsi as DT_NEEDED, and the linker resolves that name
// against the libraries already mapped and the application's own library
// directory: the folder the file was opened from is never searched. The class
// loader put the archive's images next to each other, so they are opened here,
// by path, and their sonames become reachable for the entry point that follows.
// Dependencies are not ordered on disk, so the pass repeats while it makes
// progress; what is still left cannot be opened at all.
std::vector<void*> PreloadHostLibraries(const std::string& library) {
    const std::size_t slash = library.find_last_of('/');
    const std::string directory = slash == std::string::npos ? "." : library.substr(0, slash);
    DIR* dir = ::opendir(directory.c_str());
    if (dir == nullptr) {
        return {};
    }
    std::vector<std::string> pending;
    while (const dirent* entry = ::readdir(dir)) {
        const std::string name = entry->d_name;
        if (name.size() <= 3 || name.compare(name.size() - 3, 3, ".so") != 0) {
            continue;
        }
        const std::string path = directory + "/" + name;
        if (path != library) {
            pending.push_back(path);
        }
    }
    ::closedir(dir);
    std::vector<std::pair<std::string, std::string>> missing;
    std::vector<void*> opened;
    for (bool progress = true; progress && !pending.empty();) {
        progress = false;
        missing.clear();
        for (std::size_t i = 0; i < pending.size();) {
            if (void* handle = ::dlopen(pending[i].c_str(), RTLD_NOW | RTLD_GLOBAL)) {
                TESSELLA_LOG_INFO("Tessella", "host image: preloaded %s", pending[i].c_str());
                opened.push_back(handle);
                pending.erase(pending.begin() + static_cast<std::ptrdiff_t>(i));
                progress = true;
            } else {
                const char* error = ::dlerror();
                missing.emplace_back(pending[i], error != nullptr ? error : "cannot open");
                ++i;
            }
        }
    }
    // Reporting the reason is the point: a leftover is a dependency the archive
    // needs and this device cannot provide.
    for (const auto& [path, reason] : missing) {
        TESSELLA_LOG_INFO("Tessella", "host image: %s: %s", path.c_str(), reason.c_str());
    }
    return opened;
}

std::string StartHostImage(JNIEnv* env) {
    g_host.activity = new (std::nothrow) ANativeActivity();
    g_host.callbacks = new (std::nothrow) ANativeActivityCallbacks();
    if (g_host.activity == nullptr || g_host.callbacks == nullptr) {
        return "host image: out of memory";
    }
    std::memset(g_host.activity, 0, sizeof(ANativeActivity));
    std::memset(g_host.callbacks, 0, sizeof(ANativeActivityCallbacks));
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) {
        return "host image: no Java VM";
    }
    g_host.activity->callbacks = g_host.callbacks;
    g_host.activity->vm = vm;
    g_host.activity->env = env;
    g_host.activity->clazz = g_host.clazz;
    g_host.activity->internalDataPath = g_host.internal_path.c_str();
    g_host.activity->externalDataPath = g_host.external_path.c_str();
    g_host.activity->sdkVersion = g_host.sdk;
    g_host.activity->instance = nullptr;
    g_host.activity->assetManager =
        g_host.assets != nullptr ? AAssetManager_fromJava(env, g_host.assets) : nullptr;
    g_host.activity->obbPath = g_host.obb_path.c_str();

    // The archive's other images are opened first, so the entry point's own
    // DT_NEEDED names resolve; see PreloadHostLibraries. The NVIDIA software
    // then has to be told which Java VM it lives in: the game calls into it from
    // its own threads, and without that initialisation they dereference null.
    //
    // That call cannot be made from here. The library finds its Java half by
    // name through the class loader of the Java frame that called it, and this
    // thread's frame belongs to the container, which does not carry the class
    // the archive ships. The platform activity of the archive does belong to the
    // archive's loader, so it starts a thread of its own for the call; the
    // native world waits here for the answer, because the game's threads begin
    // using the library immediately after this point.
    g_nvsi_handles = PreloadHostLibraries(g_host.library);
    g_nvsi_status.store(-1, std::memory_order_relaxed);
    if (!g_nvsi_handles.empty()) {
        // FindClass resolves against the native method's own declaring class,
        // which is the container's: the answer would be the framework's
        // NativeActivity, not the archive's platform one. The loader the
        // archive's classes live in is the one to ask.
        jclass platform = nullptr;
        if (g_bound_loader != nullptr) {
            jclass loader_type = env->GetObjectClass(g_bound_loader);
            const jmethodID load =
                env->GetMethodID(loader_type, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
            jstring name = env->NewStringUTF("android.app.NativeActivity");
            platform = static_cast<jclass>(env->CallObjectMethod(g_bound_loader, load, name));
            env->DeleteLocalRef(name);
            env->DeleteLocalRef(loader_type);
        }
        if (platform == nullptr) {
            TESSELLA_LOG_INFO("Tessella", "host image: no platform activity class");
        } else {
            const jmethodID start = env->GetStaticMethodID(platform, "nvsiInitThread", "()V");
            if (start == nullptr) {
                TESSELLA_LOG_INFO("Tessella", "host image: the platform activity has no nvsiInitThread");
            } else {
                env->CallStaticVoidMethod(platform, start);
                TESSELLA_LOG_INFO("Tessella", "host image: started the vendor init thread");
            }
            env->DeleteLocalRef(platform);
        }
        if (env->ExceptionCheck()) {
            TESSELLA_LOG_INFO("Tessella", "host image: the vendor init thread could not start");
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
        for (int waited = 0; waited < 3000 && g_nvsi_status.load() < 0; waited += 10) {
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
        }
        if (g_nvsi_status.load() < 0) {
            TESSELLA_LOG_INFO("Tessella", "host image: the vendor library is not ready yet");
        }
    }
    void* image = ::dlopen(g_host.library.c_str(), RTLD_NOW | RTLD_GLOBAL);
    if (image == nullptr) {
        const char* error = ::dlerror();
        return "host image: " + std::string(error != nullptr ? error : "cannot open the library");
    }
    // The platform makes this call when it maps a library the Java side loaded;
    // this image is mapped here, so the call is the container's.
    using OnLoad = jint (*)(JavaVM*, void*);
    if (const auto on_load = reinterpret_cast<OnLoad>(::dlsym(image, "JNI_OnLoad"));
        on_load != nullptr) {
        const jint version = on_load(vm, nullptr);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        TESSELLA_LOG_INFO("Tessella", "host image: JNI_OnLoad returned 0x%x",
                        static_cast<int>(version));
    }

    using OnCreate = void (*)(ANativeActivity*, void*, size_t);
    const auto entry = reinterpret_cast<OnCreate>(::dlsym(image, "ANativeActivity_onCreate"));
    if (entry == nullptr) {
        return "host image: the archive exports no ANativeActivity_onCreate";
    }
    entry(g_host.activity, nullptr, 0);
    char text[160];
    std::snprintf(text, sizeof(text), "host image started: sdk=%d assets=%d", g_host.sdk,
                  g_host.activity->assetManager != nullptr ? 1 : 0);
    return text;
}

// The activity lifecycle the stand-in delivers, in the callback order the
// platform uses. The stand-in numbers its events the way the container did for
// a guest, which is not that order, so the mapping stays here.
void HostLifecycle(jint event) {
    ANativeActivityCallbacks* callbacks = g_host.callbacks;
    ANativeActivity* activity = g_host.activity;
    if (callbacks == nullptr || activity == nullptr) {
        return;
    }
    switch (event) {
        case 0:
            if (callbacks->onStart != nullptr) {
                callbacks->onStart(activity);
            }
            break;
        case 1:
            if (callbacks->onResume != nullptr) {
                callbacks->onResume(activity);
            }
            break;
        case 3:
            if (callbacks->onPause != nullptr) {
                callbacks->onPause(activity);
            }
            break;
        case 4:
            if (callbacks->onStop != nullptr) {
                callbacks->onStop(activity);
            }
            break;
        case 5:
            if (callbacks->onDestroy != nullptr) {
                callbacks->onDestroy(activity);
            }
            break;
        case 6:
            if (callbacks->onWindowFocusChanged != nullptr) {
                callbacks->onWindowFocusChanged(activity, 1);
            }
            break;
        default:
            break;
    }
}

}  // namespace

// The archive's Java activity, handed over before onCreate. ANativeActivity.clazz
// is a global reference the platform makes before it calls the native entry
// point, and an archive that forwards its input to the Java side reads it on
// every touch: Unity's forwardMotionEventToDalvik looks mUnityPlayer up through
// it and drops the event when the field cannot be reached.
// The vendor library's own initialisation entry, called from a thread of the
// archive's class loader (the platform activity starts it, see StartHostImage).
// It is deliberately not serialised on the container's mutex: the caller of
// create holds that mutex until the native world is running, and this call has
// to happen inside that window.
extern "C" JNIEXPORT jint JNICALL
Java_dev_tessella_runtime_GuestNatives_nvsiInit(JNIEnv* env, jobject /*self*/) {
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) {
        return -1;
    }
    TESSELLA_LOG_INFO("Tessella", "host image: nvsiInit entered with %zu libraries",
                    g_nvsi_handles.size());
    // Whether the archive's class is reachable from this thread decides the
    // whole call: the library looks it up itself and gives up when the lookup
    // fails, so the answer is logged before the vendor code runs. Doing the
    // lookup here also shows whether it is the lookup or the vendor code that
    // never returns.
    if (jclass probe = env->FindClass("com/nvidia/nvsi/NvSecureInterfaceUtil")) {
        TESSELLA_LOG_INFO("Tessella", "host image: vendor class found");
        env->DeleteLocalRef(probe);
    } else {
        TESSELLA_LOG_INFO("Tessella", "host image: vendor class missing");
    }
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    using NvsiInit = int (*)(JavaVM*);
    int status = 0;
    for (void* handle : g_nvsi_handles) {
        const auto init = reinterpret_cast<NvsiInit>(::dlsym(handle, "nvsiInitJNI"));
        if (init == nullptr) {
            continue;
        }
        TESSELLA_LOG_INFO("Tessella", "host image: calling nvsiInitJNI at %p",
                        reinterpret_cast<void*>(init));
        status = init(vm);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        TESSELLA_LOG_INFO("Tessella", "host image: nvsiInitJNI returned %d", status);
    }
    g_nvsi_status.store(status, std::memory_order_relaxed);
    return status;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_activity(JNIEnv* env, jobject /*self*/, jobject activity) {
    const std::lock_guard lock(g_mutex);
    if (activity == nullptr) {
        return;
    }
    // A 64-bit archive gets the activity the platform would have given it. The
    // reference outlives the call, so it is a global one, replaced when a new
    // activity arrives.
    if (!g_host.library.empty()) {
        if (g_host.clazz != nullptr) {
            env->DeleteGlobalRef(g_host.clazz);
        }
        g_host.clazz = env->NewGlobalRef(activity);
    }
    if (g_container == nullptr || !g_container->Started()) {
        return;
    }
    g_container->SetActivityObject(g_container->Jni().KeepObject(env, activity));
}

// Called by the container's stand-in for android.app.NativeActivity once the
// guest's Java part has reached onCreate. This is where the archive's own
// ANativeActivity_onCreate will run, under the JIT, with the surface and the
// asset manager the container hands it.
extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_create(JNIEnv* env, jobject /*self*/, jobject /*surface*/) {
    const std::lock_guard lock(g_mutex);
    TESSELLA_LOG_INFO("Tessella", "guest native activity requested");
    if (!g_host.library.empty()) {
        LogLines(StartHostImage(env));
        g_input_live.store(true, std::memory_order_relaxed);
        return;
    }
    if (g_container == nullptr || !g_container->Started()) {
        TESSELLA_LOG_ERROR("Tessella", "native activity: no container");
        return;
    }
    const std::string report = g_container->StartNativeActivity(std::string());
    LogLines(report);
    g_input_live.store(true, std::memory_order_relaxed);
}

// The archive's 64-bit activity image, the asset manager that carries its APK
// and the roots the platform would have handed it. Kotlin arms this before the
// stand-in NativeActivity reaches onCreate; the entry point runs from create().
extern "C" JNIEXPORT jstring JNICALL
Java_dev_tessella_runtime_GuestNatives_hostImage(JNIEnv* env, jobject /*self*/, jstring library,
                                       jobject assets, jstring internal_path,
                                       jstring external_path, jstring obb_path, jint sdk) {
    const std::lock_guard lock(g_mutex);
    g_host.library = StringOf(env, library);
    g_host.internal_path = StringOf(env, internal_path);
    g_host.external_path = StringOf(env, external_path);
    g_host.obb_path = StringOf(env, obb_path);
    g_host.sdk = sdk;
    if (g_host.assets != nullptr) {
        env->DeleteGlobalRef(g_host.assets);
    }
    g_host.assets = assets != nullptr ? env->NewGlobalRef(assets) : nullptr;
    return env->NewStringUTF(("host image: " + g_host.library).c_str());
}

// The host window behind the guest's surface. ANativeWindow_fromSurface is the
// platform's own way in, and it keeps the surface's lifetime in the framework's
// hands instead of the container's. A handle holds one reference to its window:
// the one taken when the window was registered, given back when the surface is
// gone, so a pause/resume cycle does not leave a buffer queue behind.
namespace {

using WindowFromSurface = void* (*)(JNIEnv*, jobject);

WindowFromSurface WindowFromSurfaceEntry() {
    static const auto entry = [] {
        void* library = ::dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
        return library != nullptr
                   ? reinterpret_cast<WindowFromSurface>(::dlsym(library, "ANativeWindow_fromSurface"))
                   : nullptr;
    }();
    return entry;
}

void ReleaseWindow(void* window) {
    using Release = void (*)(void*);
    static const auto release = [] {
        void* library = ::dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
        return library != nullptr
                   ? reinterpret_cast<Release>(::dlsym(library, "ANativeWindow_release"))
                   : nullptr;
    }();
    if (window != nullptr && release != nullptr) {
        release(window);
    }
}

// The framework reports the activity's content rectangle as the window is laid
// out; app_glue turns it into APP_CMD_CONTENT_RECT_CHANGED, and an engine that
// sizes its drawable from app->contentRect never learns the size without it.
void DeliverContentRect(ANativeActivityCallbacks* callbacks, ANativeActivity* activity,
                        ANativeWindow* window) {
    if (callbacks == nullptr || activity == nullptr || window == nullptr ||
        callbacks->onContentRectChanged == nullptr) {
        return;
    }
    ARect rect{0, 0, ANativeWindow_getWidth(window), ANativeWindow_getHeight(window)};
    callbacks->onContentRectChanged(activity, &rect);
}

// The window the current surface produced and whether its reference is the
// container's to give back. A window the archive asked for itself is already in
// the handle table with the archive's reference, and the container must not
// release that one.
void* g_window = nullptr;
bool g_window_owned = false;

}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_windowCreated(JNIEnv* env, jobject /*self*/, jobject surface) {
    const WindowFromSurface from_surface = WindowFromSurfaceEntry();

    const std::lock_guard lock(g_mutex);
    if (!g_host.library.empty()) {
        void* window =
            (surface != nullptr && from_surface != nullptr) ? from_surface(env, surface) : nullptr;
        ANativeWindow* host_window = static_cast<ANativeWindow*>(window);
        g_host.window = host_window;
        if (host_window != nullptr) {
            // A SurfaceView's buffer queue starts in RGB_565. An engine asks the
            // platform for another format through a work fd the container has no
            // counterpart for, so its request is lost; the window is put into the
            // 8888 mode every GL renderer expects before it is handed over.
            ANativeWindow_setBuffersGeometry(host_window, 0, 0, WINDOW_FORMAT_RGBA_8888);
        }
        TESSELLA_LOG_INFO("Tessella", "host window: %p %dx%d format=%d", window,
                        host_window != nullptr ? ANativeWindow_getWidth(host_window) : 0,
                        host_window != nullptr ? ANativeWindow_getHeight(host_window) : 0,
                        host_window != nullptr ? ANativeWindow_getFormat(host_window) : 0);
        if (host_window != nullptr && g_host.callbacks != nullptr) {
            if (g_host.callbacks->onNativeWindowCreated != nullptr) {
                g_host.callbacks->onNativeWindowCreated(g_host.activity, host_window);
            }
            DeliverContentRect(g_host.callbacks, g_host.activity, host_window);
            if (g_host.callbacks->onNativeWindowRedrawNeeded != nullptr) {
                g_host.callbacks->onNativeWindowRedrawNeeded(g_host.activity, host_window);
            }
        }
        return;
    }
    if (g_container == nullptr || !g_container->Started()) {
        return;
    }
    void* window = (surface != nullptr && from_surface != nullptr)
                       ? from_surface(env, surface)
                       : nullptr;
    TESSELLA_LOG_INFO("Tessella", "guest window: %p", window);
    g_window_owned = window != nullptr && tessella::FindHostHandle(window) == 0;
    if (!g_window_owned) {
        ReleaseWindow(window);
    }
    g_window = window;
    LogLines(g_container->SetNativeWindow(window));
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_windowDestroyed(JNIEnv*, jobject /*self*/) {
    const std::lock_guard lock(g_mutex);
    if (!g_host.library.empty()) {
        if (g_host.activity != nullptr && g_host.callbacks != nullptr &&
            g_host.callbacks->onNativeWindowDestroyed != nullptr) {
            g_host.callbacks->onNativeWindowDestroyed(g_host.activity, g_host.window);
        }
        if (g_host.window != nullptr) {
            ReleaseWindow(g_host.window);
        }
        g_host.window = nullptr;
        return;
    }
    if (g_container == nullptr || !g_container->Started()) {
        return;
    }
    // The archive is told first: onNativeWindowDestroyed is the last call that
    // may still name the window.
    LogLines(g_container->SetNativeWindow(nullptr));
    if (g_window_owned) {
        ReleaseWindow(g_window);
    }
    g_window_owned = false;
    g_window = nullptr;
}

// The window the archive draws into was re-laid out: its surface has a new
// size. The platform tells the activity that its window was resized and that it
// needs a redraw, and an engine that lays out from the callback -- rather than
// asking EGL for the surface size every frame -- only learns about a rotation
// this way.
extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_windowResized(JNIEnv*, jobject /*self*/) {
    const std::lock_guard lock(g_mutex);
    if (!g_host.library.empty()) {
        if (g_host.activity != nullptr && g_host.callbacks != nullptr) {
            if (g_host.callbacks->onNativeWindowResized != nullptr) {
                g_host.callbacks->onNativeWindowResized(g_host.activity, g_host.window);
            }
            if (g_host.callbacks->onNativeWindowRedrawNeeded != nullptr) {
                g_host.callbacks->onNativeWindowRedrawNeeded(g_host.activity, g_host.window);
            }
            DeliverContentRect(g_host.callbacks, g_host.activity, g_host.window);
        }
        return;
    }
    if (g_container == nullptr || !g_container->Started()) {
        return;
    }
    LogLines(g_container->ResizeNativeWindow());
}

// A native activity reads its touches from the window's input queue, and the
// platform hands that queue over when the window becomes active -- whatever
// view the archive chose to put in it. The stand-in for android.app.NativeActivity
// delivers it with the surface it hands over; this entry is for an archive that
// installs its own surface and never names one to the container.
extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_inputQueue(JNIEnv*, jobject /*self*/) {
    const std::lock_guard lock(g_mutex);
    if (g_container == nullptr || !g_container->Started()) {
        return;
    }
    LogLines(g_container->SetNativeInputQueue());
}

namespace {

// MotionEvent's accessors, looked up once. Touches arrive up to 120 times a
// second and each one crosses JNI a dozen times, so the lookups cannot repeat.
struct MotionAccessors {
    jmethodID action = nullptr;
    jmethodID pointer_count = nullptr;
    jmethodID pointer_id = nullptr;
    jmethodID x = nullptr;
    jmethodID y = nullptr;
    jmethodID raw_x = nullptr;
    jmethodID raw_y = nullptr;
    jmethodID pressure = nullptr;
    jmethodID size = nullptr;
    jmethodID tool_type = nullptr;
    jmethodID source = nullptr;
    jmethodID device_id = nullptr;
    jmethodID meta_state = nullptr;
    jmethodID flags = nullptr;
    jmethodID edge_flags = nullptr;
    jmethodID down_time = nullptr;
    jmethodID event_time = nullptr;
    // The analog axes of a controller event: getAxisValue(axis, pointerIndex).
    jmethodID axis_value = nullptr;
};

const MotionAccessors& Accessors(JNIEnv* env, jobject event) {
    static MotionAccessors accessors;
    if (accessors.pointer_count != nullptr) {
        return accessors;
    }
    jclass type = env->GetObjectClass(event);
    if (type == nullptr) {
        return accessors;
    }
    accessors.action = env->GetMethodID(type, "getAction", "()I");
    accessors.pointer_count = env->GetMethodID(type, "getPointerCount", "()I");
    accessors.pointer_id = env->GetMethodID(type, "getPointerId", "(I)I");
    accessors.x = env->GetMethodID(type, "getX", "(I)F");
    accessors.y = env->GetMethodID(type, "getY", "(I)F");
    accessors.raw_x = env->GetMethodID(type, "getRawX", "(I)F");
    accessors.raw_y = env->GetMethodID(type, "getRawY", "(I)F");
    accessors.pressure = env->GetMethodID(type, "getPressure", "(I)F");
    accessors.size = env->GetMethodID(type, "getSize", "(I)F");
    accessors.tool_type = env->GetMethodID(type, "getToolType", "(I)I");
    accessors.source = env->GetMethodID(type, "getSource", "()I");
    accessors.device_id = env->GetMethodID(type, "getDeviceId", "()I");
    accessors.meta_state = env->GetMethodID(type, "getMetaState", "()I");
    accessors.flags = env->GetMethodID(type, "getFlags", "()I");
    accessors.edge_flags = env->GetMethodID(type, "getEdgeFlags", "()I");
    accessors.down_time = env->GetMethodID(type, "getDownTime", "()J");
    accessors.event_time = env->GetMethodID(type, "getEventTime", "()J");
    accessors.axis_value = env->GetMethodID(type, "getAxisValue", "(II)F");
    env->DeleteLocalRef(type);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    return accessors;
}

// KeyEvent's accessors, looked up once: the ids stay valid for the life of the
// process and a back press must not repeat ten JNI lookups.
struct KeyAccessors {
    jmethodID action = nullptr;
    jmethodID key_code = nullptr;
    jmethodID meta_state = nullptr;
    jmethodID repeat_count = nullptr;
    jmethodID source = nullptr;
    jmethodID device_id = nullptr;
    jmethodID flags = nullptr;
    jmethodID scan_code = nullptr;
    jmethodID down_time = nullptr;
    jmethodID event_time = nullptr;
};

const KeyAccessors& AccessorsForKey(JNIEnv* env, jobject event) {
    static KeyAccessors accessors;
    if (accessors.key_code != nullptr) {
        return accessors;
    }
    jclass type = env->GetObjectClass(event);
    if (type == nullptr) {
        return accessors;
    }
    accessors.action = env->GetMethodID(type, "getAction", "()I");
    accessors.key_code = env->GetMethodID(type, "getKeyCode", "()I");
    accessors.meta_state = env->GetMethodID(type, "getMetaState", "()I");
    accessors.repeat_count = env->GetMethodID(type, "getRepeatCount", "()I");
    accessors.source = env->GetMethodID(type, "getSource", "()I");
    accessors.device_id = env->GetMethodID(type, "getDeviceId", "()I");
    accessors.flags = env->GetMethodID(type, "getFlags", "()I");
    accessors.scan_code = env->GetMethodID(type, "getScanCode", "()I");
    accessors.down_time = env->GetMethodID(type, "getDownTime", "()J");
    accessors.event_time = env->GetMethodID(type, "getEventTime", "()J");
    env->DeleteLocalRef(type);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    return accessors;
}

}  // namespace

// Every touch the guest's window receives, already translated into the
// archive's own pixels by the guest frame. A native activity reads its input
// through AInputQueue, never through the view it drew on, so the event is
// queued there and the archive's own loop picks it up -- the same path the
// platform gives a native activity on a device.
//
// Answers true when the event went to the queue. An archive that has not taken
// the queue is an ordinary Java window: the frame then offers the event to its
// activity, which dispatches it to the views.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_tessella_runtime_GuestNatives_touch(JNIEnv* env, jobject /*self*/, jobject event) {
    if (event == nullptr || !g_input_live.load(std::memory_order_relaxed)) {
        return JNI_FALSE;
    }
    if (tessella::GuestInputQueue::Instance().ReadFd() < 0) {
        return JNI_FALSE;
    }
    const MotionAccessors& methods = Accessors(env, event);
    if (methods.action == nullptr || methods.x == nullptr || methods.raw_x == nullptr ||
        methods.pointer_count == nullptr) {
        return JNI_FALSE;
    }
    tessella::InputEvent input;
    input.type = 2;  // AINPUT_EVENT_TYPE_MOTION
    input.action = env->CallIntMethod(event, methods.action);
    input.source = env->CallIntMethod(event, methods.source);
    input.device_id = env->CallIntMethod(event, methods.device_id);
    input.meta_state = env->CallIntMethod(event, methods.meta_state);
    input.flags = env->CallIntMethod(event, methods.flags);
    input.edge_flags = env->CallIntMethod(event, methods.edge_flags);
    input.down_time = env->CallLongMethod(event, methods.down_time);
    input.event_time = env->CallLongMethod(event, methods.event_time);
    // A controller event carries its analog axes in the event itself; a touch
    // carries none. The queue keeps both in one shape, and the guest's
    // AMotionEvent_getAxisValue answers them by their AMOTION_EVENT_AXIS_* id.
    // The device bits of GAMEPAD (0x400) and JOYSTICK (0x1000000), without
    // the CLASS_BUTTON bit they share with KEYBOARD: a partial mask would
    // read axes of every button device's motion events.
    if ((input.source & 0x01000400) != 0 && methods.axis_value != nullptr) {
        input.has_axes = 1;
        // The ids the axes of a standard gamepad arrive under, nothing else
        // read: the JNI crossing stays as short as the touch path's.
        static const std::int32_t kForwardedAxes[] = {
            0, 1, 11, 12, 13, 14, 15, 16, 17, 18, 22, 23,
        };
        for (std::int32_t axis : kForwardedAxes) {
            input.axes[axis] = env->CallFloatMethod(event, methods.axis_value, axis, 0);
        }
    }
    const jint count = env->CallIntMethod(event, methods.pointer_count);
    for (jint index = 0; index < count && index < 10; ++index) {
        tessella::InputPointer pointer;
        pointer.id = env->CallIntMethod(event, methods.pointer_id, index);
        pointer.x = env->CallFloatMethod(event, methods.x, index);
        pointer.y = env->CallFloatMethod(event, methods.y, index);
        // A native activity whose window covers the display sees raw and local
        // coordinates in the same space; the guest's window is the whole virtual
        // screen, so they agree here as well. The event's own raw coordinates
        // describe the phone and are of no use to the guest: forwarding them
        // made every position outside the letterbox land somewhere else.
        pointer.raw_x = pointer.x;
        pointer.raw_y = pointer.y;
        pointer.pressure = env->CallFloatMethod(event, methods.pressure, index);
        pointer.size = env->CallFloatMethod(event, methods.size, index);
        if (methods.tool_type != nullptr) {
            pointer.tool_type = env->CallIntMethod(event, methods.tool_type, index);
        }
        input.pointers.push_back(pointer);
    }
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return JNI_FALSE;
    }
    // A controller event has no pointers of its own; its axes are the event.
    if (input.pointers.empty() && input.has_axes == 0) {
        return JNI_FALSE;
    }
    if (!input.pointers.empty() &&
        g_first_touch.exchange(false, std::memory_order_relaxed)) {
        TESSELLA_LOG_INFO("Tessella", "input: first touch action=%d pointers=%d x=%.1f y=%.1f",
                        static_cast<int>(input.action),
                        static_cast<int>(input.pointers.size()), input.pointers[0].x,
                        input.pointers[0].y);
    }
    // The archive took the queue and reads it on its own thread; the event is
    // now the queue's, and the Java view tree is not offered it again. The
    // archive reaches Java with the copy it dispatches itself, which is what
    // the platform does for a window that took its input queue.
    return tessella::GuestInputQueue::Instance().Push(std::move(input)) ? JNI_TRUE : JNI_FALSE;
}

// One key the guest's window received. A native activity reads every key
// through AInputQueue: the platform's NativeActivity takes its window's input
// queue, so neither the view tree nor the activity's own dispatchKeyEvent sees
// a key the archive's native loop is waiting for. The event is queued as
// AINPUT_EVENT_TYPE_KEY and reaches the archive through the AKeyEvent family,
// in the shape a device gives it.
//
// Answers true when the event went to the queue. An archive without a native
// input loop is an ordinary Java window, and the caller delivers the key to its
// activity instead.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_tessella_runtime_GuestNatives_key(JNIEnv* env, jobject /*self*/, jobject event) {
    if (event == nullptr || !g_input_live.load(std::memory_order_relaxed)) {
        return JNI_FALSE;
    }
    if (tessella::GuestInputQueue::Instance().ReadFd() < 0) {
        return JNI_FALSE;
    }
    const KeyAccessors& methods = AccessorsForKey(env, event);
    if (methods.action == nullptr || methods.key_code == nullptr ||
        methods.event_time == nullptr) {
        return JNI_FALSE;
    }
    tessella::InputEvent input;
    input.type = 1;  // AINPUT_EVENT_TYPE_KEY
    input.action = env->CallIntMethod(event, methods.action);
    input.key_code = env->CallIntMethod(event, methods.key_code);
    input.meta_state = env->CallIntMethod(event, methods.meta_state);
    input.repeat_count = env->CallIntMethod(event, methods.repeat_count);
    input.source = env->CallIntMethod(event, methods.source);
    input.device_id = env->CallIntMethod(event, methods.device_id);
    input.flags = env->CallIntMethod(event, methods.flags);
    input.scan_code = env->CallIntMethod(event, methods.scan_code);
    input.down_time = env->CallLongMethod(event, methods.down_time);
    input.event_time = env->CallLongMethod(event, methods.event_time);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return JNI_FALSE;
    }
    return tessella::GuestInputQueue::Instance().Push(std::move(input)) ? JNI_TRUE : JNI_FALSE;
}

// Android's activity lifecycle, forwarded to the archive's callbacks in the
// order the platform sends them.
extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_lifecycle(JNIEnv* env, jobject /*self*/, jint event) {
    const std::lock_guard lock(g_mutex);
    if (g_host.activity != nullptr) {
        HostLifecycle(event);
        return;
    }
    if (g_container == nullptr || !g_container->Started()) {
        return;
    }
    if (event == 6) {
        // onWindowFocusChanged takes a boolean.
        LogLines(g_container->NotifyNative(6, 1, true));
    } else if (event >= 0 && event <= 5) {
        LogLines(g_container->NotifyNative(event, 0, false));
    } else {
        TESSELLA_LOG_INFO("Tessella", "lifecycle: unknown event %d",
                            static_cast<int>(event));
    }
    (void)env;
}

namespace {

// Writes a reference field the platform would normally have set on an Activity.
//
// The platform denies reflection on these fields to a caller that targets a
// current SDK (max-target-o). The write is therefore made from a thread
// attached to the VM: ART builds a JNI access context from the first Java frame
// on the stack and treats a thread without one as trusted, which the non-SDK
// policy lets through. Called from a class of this application the same lookup
// and write are denied.
bool WriteTrustedField(JNIEnv* env, jobject target, const char* name, const char* signature,
                       jobject value) {
    // A null value is a legitimate write: GuestActionBar clears mParent for
    // the one call that builds the action bar.
    if (target == nullptr) {
        return false;
    }
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) {
        return false;
    }
    jclass target_class = env->GetObjectClass(target);
    if (target_class == nullptr) {
        return false;
    }
    auto target_class_ref = static_cast<jclass>(env->NewGlobalRef(target_class));
    jobject target_ref = env->NewGlobalRef(target);
    jobject value_ref = value != nullptr ? env->NewGlobalRef(value) : nullptr;
    env->DeleteLocalRef(target_class);
    std::atomic<bool> written{false};
    std::thread worker([&] {
        JNIEnv* worker_env = nullptr;
        if (vm->AttachCurrentThreadAsDaemon(&worker_env, nullptr) != JNI_OK) {
            return;
        }
        jfieldID field = worker_env->GetFieldID(target_class_ref, name, signature);
        if (field != nullptr) {
            worker_env->SetObjectField(target_ref, field, value_ref);
            written = worker_env->ExceptionCheck() == JNI_FALSE;
        }
        if (worker_env->ExceptionCheck()) {
            worker_env->ExceptionDescribe();
            worker_env->ExceptionClear();
        }
        vm->DetachCurrentThread();
    });
    worker.join();
    if (value_ref != nullptr) {
        env->DeleteGlobalRef(value_ref);
    }
    env->DeleteGlobalRef(target_ref);
    env->DeleteGlobalRef(target_class_ref);
    return written;
}

// Resolves a method the non-SDK policy denies to this application.
//
// The lookup is made on a thread attached without a Java frame: ART builds the
// access context from the first frame on the stack and treats the absence of
// one as trusted, the same way WriteTrustedField reaches its field. The id is
// then used from the caller's thread, where the policy is no longer consulted.
jmethodID FindTrustedMethod(JNIEnv* env, jclass target, const char* name,
                            const char* signature) {
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) {
        return nullptr;
    }
    auto target_ref = static_cast<jclass>(env->NewGlobalRef(target));
    if (target_ref == nullptr) {
        return nullptr;
    }
    std::atomic<jmethodID> found{nullptr};
    std::thread worker([&] {
        JNIEnv* worker_env = nullptr;
        if (vm->AttachCurrentThreadAsDaemon(&worker_env, nullptr) != JNI_OK) {
            return;
        }
        jmethodID method = worker_env->GetMethodID(target_ref, name, signature);
        if (worker_env->ExceptionCheck()) {
            worker_env->ExceptionDescribe();
            worker_env->ExceptionClear();
        }
        found = method;
        vm->DetachCurrentThread();
    });
    worker.join();
    env->DeleteGlobalRef(target_ref);
    return found;
}

// Reads the range the kernel reports as this process's argv strings. Fields 48
// and 49 of /proc/self/stat are arg_start and arg_end; both follow the comm in
// parentheses and are counted from field 3, the state.
bool ReadArgumentRange(uintptr_t* start, uintptr_t* end) {
    std::FILE* stat = std::fopen("/proc/self/stat", "re");
    if (stat == nullptr) {
        return false;
    }
    char line[1024];
    const char* text = std::fgets(line, sizeof(line), stat);
    std::fclose(stat);
    if (text == nullptr) {
        return false;
    }
    // The comm may itself contain spaces and parentheses, so only the last ')'
    // separates it from the numeric fields.
    const char* cursor = std::strrchr(text, ')');
    if (cursor == nullptr) {
        return false;
    }
    ++cursor;
    uintptr_t found[2] = {};
    int field = 3;
    while (field <= 49 && *cursor != '\0' && *cursor != '\n') {
        while (*cursor == ' ') {
            ++cursor;
        }
        const char* token = cursor;
        while (*cursor != '\0' && *cursor != ' ' && *cursor != '\n') {
            ++cursor;
        }
        if (field == 48 || field == 49) {
            uintptr_t value = 0;
            for (const char* digit = token; digit < cursor; ++digit) {
                if (*digit < '0' || *digit > '9') {
                    return false;
                }
                value = value * 10 + static_cast<uintptr_t>(*digit - '0');
            }
            found[field - 48] = value;
        }
        ++field;
    }
    if (found[0] == 0 || found[1] <= found[0]) {
        return false;
    }
    *start = found[0];
    *end = found[1];
    return true;
}

// Writes the name over the argv strings and pads the rest with zeroes, which is
// how Android itself renames a process: /proc/self/cmdline answers with that
// range up to the first zero. Guest code that reads the file to learn which of
// its processes it runs in then sees the name the archive's manifest declares,
// although the container hosts every component in one process.
bool WriteProcessName(const char* name) {
    uintptr_t start = 0;
    uintptr_t end = 0;
    if (!ReadArgumentRange(&start, &end)) {
        return false;
    }
    const size_t room = static_cast<size_t>(end - start);
    const size_t length = std::strlen(name);
    if (length == 0 || length >= room) {
        return false;
    }
    char* argv = reinterpret_cast<char*>(start);
    std::memset(argv, 0, room);
    std::memcpy(argv, name, length);
    return true;
}

}  // namespace

// Writes Activity.mUiThread.
//
// Activity.runOnUiThread compares against it: with the field null every
// runOnUiThread only posts. Work an archive queues from onCreate then lands
// after onResume, and an archive that resumes with what that work was supposed
// to publish dies there -- Jetpack Joyride's Facebook client dereferences the
// singleton its posted runnable creates.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_tessella_runtime_GuestNatives_setActivityUiThread(JNIEnv* env, jclass /*self*/, jobject activity,
                                                 jobject thread) {
    return WriteTrustedField(env, activity, "mUiThread", "Ljava/lang/Thread;", thread)
               ? JNI_TRUE
               : JNI_FALSE;
}

// Writes Activity.mParent, which is what makes an archive's activity a child of
// the container's one.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_tessella_runtime_GuestNatives_setActivityParent(JNIEnv* env, jclass /*self*/, jobject activity,
                                               jobject parent) {
    return WriteTrustedField(env, activity, "mParent", "Landroid/app/Activity;", parent)
               ? JNI_TRUE
               : JNI_FALSE;
}

// Delivers a result the framework would have dispatched itself.
//
// A guest activity is attached by hand and has no ActivityClientRecord, so
// ActivityThread never sends it the result of an activity it started. A
// permission request is answered by the container (the grants an archive asks
// for are already held), and its result enters the framework through the
// activity's own dispatcher: that is what finds the requesting fragment by
// who-id and calls its onRequestPermissionsResult. The dispatcher is hidden
// from this application, hence the trusted lookup.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_tessella_runtime_GuestNatives_dispatchActivityResult(JNIEnv* env, jclass /*self*/,
                                                    jobject activity, jstring who,
                                                    jint request_code, jint result_code,
                                                    jobject data) {
    if (activity == nullptr || who == nullptr) {
        return JNI_FALSE;
    }
    jclass activity_class = env->GetObjectClass(activity);
    if (activity_class == nullptr) {
        return JNI_FALSE;
    }
    jmethodID method = FindTrustedMethod(
        env, activity_class, "dispatchActivityResult",
        "(Ljava/lang/String;IILandroid/content/Intent;Ljava/lang/String;)V");
    env->DeleteLocalRef(activity_class);
    if (method == nullptr) {
        return JNI_FALSE;
    }
    env->CallVoidMethod(activity, method, who, request_code, result_code, data,
                        static_cast<jstring>(nullptr));
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// Gives this process the name the archive declared for the component the
// container hosts. Answers false when the kernel's argv area is missing or too
// small for the name, and the process keeps the container's own name.
extern "C" JNIEXPORT jboolean JNICALL
Java_dev_tessella_runtime_GuestNatives_setProcessName(JNIEnv* env, jclass /*self*/, jstring name) {
    if (name == nullptr) {
        return JNI_FALSE;
    }
    const char* text = env->GetStringUTFChars(name, nullptr);
    if (text == nullptr) {
        return JNI_FALSE;
    }
    const bool written = WriteProcessName(text);
    env->ReleaseStringUTFChars(name, text);
    // The Java side keeps its own copy: Application.getProcessName() and
    // ActivityThread.currentProcessName() answer from the bind data, not from
    // argv. Libraries compare it with the package to find the main process and
    // name files after it -- Glance's DataStore wrote
    // "...-dev.dfd.tessella.debug:guest.preferences_pb", and the shared
    // storage refuses the ':'. The bind data is hidden API, so the write runs
    // on a thread with no Java frame (see WriteTrustedField).
    JavaVM* vm = nullptr;
    bool bound = false;
    if (env->GetJavaVM(&vm) == JNI_OK) {
        jstring name_ref = static_cast<jstring>(env->NewGlobalRef(name));
        std::thread worker([&] {
            JNIEnv* worker_env = nullptr;
            if (vm->AttachCurrentThreadAsDaemon(&worker_env, nullptr) != JNI_OK) {
                return;
            }
            jclass thread_class = worker_env->FindClass("android/app/ActivityThread");
            jmethodID current =
                thread_class != nullptr
                    ? worker_env->GetStaticMethodID(thread_class, "currentActivityThread",
                                                    "()Landroid/app/ActivityThread;")
                    : nullptr;
            jobject activity_thread =
                current != nullptr ? worker_env->CallStaticObjectMethod(thread_class, current)
                                   : nullptr;
            jfieldID bind_field =
                activity_thread != nullptr
                    ? worker_env->GetFieldID(thread_class, "mBoundApplication",
                                             "Landroid/app/ActivityThread$AppBindData;")
                    : nullptr;
            jobject bind_data = bind_field != nullptr
                                    ? worker_env->GetObjectField(activity_thread, bind_field)
                                    : nullptr;
            if (bind_data != nullptr) {
                jclass bind_class = worker_env->GetObjectClass(bind_data);
                jfieldID process_field =
                    worker_env->GetFieldID(bind_class, "processName", "Ljava/lang/String;");
                if (process_field != nullptr) {
                    worker_env->SetObjectField(bind_data, process_field, name_ref);
                    bound = worker_env->ExceptionCheck() == JNI_FALSE;
                }
            }
            if (worker_env->ExceptionCheck()) {
                worker_env->ExceptionClear();
            }
            vm->DetachCurrentThread();
        });
        worker.join();
        env->DeleteGlobalRef(name_ref);
    }
    return written || bound ? JNI_TRUE : JNI_FALSE;
}

// The archive's own network switch. The guest's sockets are answered by this
// process, so one application can be kept offline without touching the device:
// the platform's resolver and every public peer fail as if the interface had no
// route, while loopback keeps working.
extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_network(JNIEnv* /*env*/, jclass /*self*/, jboolean enabled) {
    tessella::SetGuestNetworkEnabled(enabled == JNI_TRUE);
}

// The picture the guest draws passes through a sharpening pass on its way to
// the panel. Read here, before the guest's library is mapped and its context
// exists, so nothing has to change under a half-drawn frame. The path is where
// this run writes down which GL API the guest asked EGL for; the archive's page
// shows it, so turning the setting on is not a guess.
extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_imageEnhance(JNIEnv* env, jclass /*self*/, jint mode,
                                          jstring probe_path) {
    tessella::image::Configure(mode);
    tessella::image::ProbeFile(StringOf(env, probe_path).c_str());
}

// Tessella: "destravar FPS" (GuestScreen.fpsUnlocked), lido pelo HLE de
// eglSwapInterval.
// Junto com MSAA e filtro anisotrópico forçados (eglChooseConfig e
// glTexParameter no HLE).
extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_graphicsTweaks(JNIEnv* /*env*/, jclass /*self*/, jboolean fps_unlock,
                                            jint msaa, jint anisotropy) {
    tessella::engine::ResetRuntimeDiagnostics();
    tessella::engine::SetFpsUnlocked(fps_unlock == JNI_TRUE);
    tessella::engine::SetMsaa(msaa);
    tessella::engine::SetAnisotropy(anisotropy);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_reportJavaSwapInterval(JNIEnv* /*env*/, jclass /*self*/,
                                                    jint requested, jint applied,
                                                    jboolean zero_rejected) {
    tessella::engine::RecordSwapInterval(requested, applied, zero_rejected == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_reportJavaMsaa(JNIEnv* /*env*/, jclass /*self*/, jboolean applied,
                                            jboolean fallback) {
    tessella::engine::RecordMsaaResult(applied == JNI_TRUE, fallback == JNI_TRUE);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_dev_tessella_runtime_GuestNatives_enhancementDiagnostics(JNIEnv* env, jclass /*self*/) {
    jint values[12] = {};
    tessella::engine::ReadRuntimeDiagnostics(values);
    jintArray out = env->NewIntArray(12);
    if (out != nullptr) {
        env->SetIntArrayRegion(out, 0, 12, values);
    }
    return out;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_setTargetFps(JNIEnv* /*env*/, jclass /*self*/, jint fps) {
    tessella::engine::SetTargetFps(fps);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_setFpsUnlocked(JNIEnv* /*env*/, jclass /*self*/, jboolean enabled) {
    tessella::engine::SetFpsUnlocked(enabled == JNI_TRUE);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_setDisplayRefreshRate(JNIEnv* /*env*/, jclass /*self*/, jfloat hz) {
    tessella::engine::SetDisplayRefreshRate(hz);
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_tessella_runtime_GuestNatives_swapCount(JNIEnv* /*env*/, jclass /*self*/) {
    return static_cast<jlong>(tessella::engine::SwapCount());
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_resetSwapCount(JNIEnv* /*env*/, jclass /*self*/) {
    tessella::engine::ResetSwapCount();
}

// Called from GuestPresent, which the archive's own EGL code reaches through a
// call injected into its dex. An application that presents from Java has no
// window this process ever saw, so the finished frame is sharpened here, on the
// presenting thread, with its context current and one swap away from the panel.
extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestPresent_nativePresent(JNIEnv* /*env*/, jobject /*self*/) {
    tessella::image::PresentNow();
    const std::uint64_t swaps = tessella::engine::PaceFrame();
    double measured_fps = 0.0;
    int target_fps = 0;
    bool unlocked = false;
    if (tessella::engine::SampleSwapCadence(swaps, &measured_fps, &target_fps, &unlocked)) {
        TESSELLA_LOG_INFO("Tessella",
                        "fps: measured %.1f fps (target=%d, unlock=%d, swaps=%llu, java)",
                        measured_fps, target_fps, unlocked ? 1 : 0,
                        static_cast<unsigned long long>(swaps));
    }
}

// super.setRenderer from a GLSurfaceView subclass, rewritten to GuestPresent:
// the framework's method, whatever the subclass overrides.
extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestPresent_nativeSetRenderer(JNIEnv* env, jobject /*self*/, jobject view,
                                               jobject renderer) {
    jclass type = env->FindClass("android/opengl/GLSurfaceView");
    if (type == nullptr) {
        return;
    }
    const jmethodID method =
        env->GetMethodID(type, "setRenderer", "(Landroid/opengl/GLSurfaceView$Renderer;)V");
    if (method != nullptr) {
        env->CallNonvirtualVoidMethod(view, type, method, renderer);
    }
    env->DeleteLocalRef(type);
}

// Guest dex that asks for a direct buffer gets its bytes from the guest arena.
// The bridge mirrors a host buffer into the arena, and a mirror only travels
// back when the guest asks for the address again; an archive that hands the
// buffer to native code once and keeps writing through that address (a video
// decoder filling its frame) writes where the framework does not read, and the
// picture stays black. Memory allocated here has no mirror: the guest writes
// and the framework reads the same block.
extern "C" JNIEXPORT jobject JNICALL
Java_dev_tessella_runtime_GuestNatives_nativeAllocateDirect(JNIEnv* env, jclass /*self*/, jint size) {
    if (g_container == nullptr || !g_container->Started() || size <= 0) {
        return nullptr;
    }
    const std::uint32_t address =
        g_container->Imports().AllocateData(static_cast<std::uint32_t>(size));
    if (address == 0) {
        return nullptr;
    }
    return env->NewDirectByteBuffer(static_cast<void*>(g_container->Arena().Ptr(address)), size);
}

// The address a guest buffer was handed out with, so its release can name it
// after the Java object is gone. Zero means "not one of ours", which leaves the
// framework's allocator untouched.
extern "C" JNIEXPORT jlong JNICALL
Java_dev_tessella_runtime_GuestNatives_nativeAddress(JNIEnv* env, jclass /*self*/, jobject buffer) {
    if (buffer == nullptr) {
        return 0;
    }
    return reinterpret_cast<jlong>(env->GetDirectBufferAddress(buffer));
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_nativeReleaseDirect(JNIEnv* /*env*/, jclass /*self*/,
                                                 jlong address) {
    if (g_container == nullptr || !g_container->Started() || address == 0) {
        return;
    }
    g_container->Imports().ReleaseData(static_cast<std::uint32_t>(address));
}


// Tessella: cheats (busca/edição/congelamento na memória do guest). Ver
// tessella_cheats.h e dev.tessella.runtime.GuestCheats.
extern "C" JNIEXPORT jlong JNICALL
Java_dev_tessella_runtime_GuestCheats_nativeSearch(JNIEnv*, jclass, jint width, jint compare, jlong value) {
    return tessella::engine::cheats::Search(width, static_cast<tessella::engine::cheats::Compare>(compare), value);
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_tessella_runtime_GuestCheats_nativeRefine(JNIEnv*, jclass, jint compare, jlong value) {
    return tessella::engine::cheats::Refine(static_cast<tessella::engine::cheats::Compare>(compare), value);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestCheats_nativeReset(JNIEnv*, jclass) {
    tessella::engine::cheats::Reset();
}

// Pares (endereço, valor) achatados num long[]: [a0, v0, a1, v1, ...].
extern "C" JNIEXPORT jlongArray JNICALL
Java_dev_tessella_runtime_GuestCheats_nativeCandidates(JNIEnv* env, jclass, jint max) {
    const auto list = tessella::engine::cheats::Candidates(max);
    jlongArray out = env->NewLongArray(static_cast<jsize>(list.size() * 2));
    std::vector<jlong> flat;
    flat.reserve(list.size() * 2);
    for (const auto& c : list) {
        flat.push_back(static_cast<jlong>(c.address));
        flat.push_back(static_cast<jlong>(c.value));
    }
    if (!flat.empty()) env->SetLongArrayRegion(out, 0, static_cast<jsize>(flat.size()), flat.data());
    return out;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_tessella_runtime_GuestCheats_nativeWrite(JNIEnv*, jclass, jlong address, jint width, jlong value) {
    return tessella::engine::cheats::Write(static_cast<std::uint32_t>(address), width, value) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestCheats_nativeFreeze(JNIEnv*, jclass, jlong address, jint width, jlong value, jboolean on) {
    if (on == JNI_TRUE) {
        tessella::engine::cheats::Freeze(static_cast<std::uint32_t>(address), width, value);
    } else {
        tessella::engine::cheats::Unfreeze(static_cast<std::uint32_t>(address));
    }
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestCheats_nativeUnfreezeAll(JNIEnv*, jclass) {
    tessella::engine::cheats::UnfreezeAll();
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_dev_tessella_runtime_GuestCheats_nativeReadAddresses(JNIEnv* env, jclass, jlongArray addresses, jint width) {
    if (addresses == nullptr) {
        return env->NewLongArray(0);
    }
    const jsize count = env->GetArrayLength(addresses);
    std::vector<jlong> raw(static_cast<std::size_t>(count));
    if (count > 0) {
        env->GetLongArrayRegion(addresses, 0, count, raw.data());
    }
    std::vector<std::uint32_t> req;
    req.reserve(raw.size());
    for (jlong a : raw) {
        req.push_back(static_cast<std::uint32_t>(a));
    }
    const auto list = tessella::engine::cheats::ReadAddresses(req, width);
    jlongArray out = env->NewLongArray(static_cast<jsize>(list.size() * 2));
    std::vector<jlong> flat;
    flat.reserve(list.size() * 2);
    for (const auto& c : list) {
        flat.push_back(static_cast<jlong>(c.address));
        flat.push_back(static_cast<jlong>(c.value));
    }
    if (!flat.empty()) env->SetLongArrayRegion(out, 0, static_cast<jsize>(flat.size()), flat.data());
    return out;
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_tessella_runtime_GuestCheats_nativeDescribe(JNIEnv* env, jclass, jlong address) {
    return env->NewStringUTF(tessella::engine::cheats::Describe(static_cast<std::uint32_t>(address)).c_str());
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_tessella_runtime_GuestCheats_nativeResolve(JNIEnv* env, jclass, jstring text) {
    std::uint32_t address = 0;
    return tessella::engine::cheats::Resolve(StringOf(env, text), &address) ? static_cast<jlong>(address) : -1;
}

// Tessella: aparelho informado ao jogo (GuestDevice). Pares chave/valor
// achatados: [k0, v0, k1, v1, ...]; vazio volta ao perfil do container.
extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_runtime_GuestNatives_deviceProperties(JNIEnv* env, jclass, jobjectArray pairs) {
    std::vector<std::pair<std::string, std::string>> list;
    const jsize count = pairs != nullptr ? env->GetArrayLength(pairs) : 0;
    for (jsize i = 0; i + 1 < count; i += 2) {
        auto key = static_cast<jstring>(env->GetObjectArrayElement(pairs, i));
        auto value = static_cast<jstring>(env->GetObjectArrayElement(pairs, i + 1));
        list.emplace_back(StringOf(env, key), StringOf(env, value));
        env->DeleteLocalRef(key);
        env->DeleteLocalRef(value);
    }
    tessella::SetGuestPropertyOverrides(std::move(list));
}
