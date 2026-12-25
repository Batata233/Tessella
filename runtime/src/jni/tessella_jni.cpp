// Tessella — ponte JNI do motor híbrido e da camada de mods.
// Lado Kotlin: dev.tessella.engine.TessellaNative.

#include <jni.h>

#include <algorithm>
#include <string>
#include <utility>
#include <vector>

#include "tessella/last_run_report.h"
#include "tessella/tessella_aot.h"
#include "tessella/tessella_mods.h"
#include "tessella/tessella_hooks.h"

namespace {

std::string Utf(JNIEnv* env, jstring value) {
    if (value == nullptr) {
        return {};
    }
    const char* chars = env->GetStringUTFChars(value, nullptr);
    std::string out = chars != nullptr ? chars : "";
    if (chars != nullptr) {
        env->ReleaseStringUTFChars(value, chars);
    }
    return out;
}

std::vector<std::uint8_t> Bytes(JNIEnv* env, jbyteArray array) {
    if (array == nullptr) {
        return {};
    }
    const jsize length = env->GetArrayLength(array);
    std::vector<std::uint8_t> out(static_cast<std::size_t>(length));
    env->GetByteArrayRegion(array, 0, length, reinterpret_cast<jbyte*>(out.data()));
    return out;
}

}  // namespace

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_engine_TessellaNative_configure(JNIEnv* env, jobject, jint mode, jstring cache_dir) {
    using tessella::engine::ExecutionMode;
    ExecutionMode value = ExecutionMode::DynamicJit;
    if (mode == 1) {
        value = ExecutionMode::StaticFull;
    } else if (mode == 2) {
        value = ExecutionMode::HybridAuto;
    }
    tessella::engine::Configure(value, Utf(env, cache_dir));
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_engine_TessellaNative_setStaticEntries(JNIEnv* env, jobject, jstring file,
                                                       jlong size, jintArray entries) {
    std::vector<std::uint32_t> values;
    if (entries != nullptr) {
        const jsize length = env->GetArrayLength(entries);
        values.resize(static_cast<std::size_t>(length));
        env->GetIntArrayRegion(entries, 0, length, reinterpret_cast<jint*>(values.data()));
    }
    tessella::engine::SetStaticEntries(Utf(env, file), static_cast<std::uint64_t>(size),
                                       std::move(values));
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_engine_TessellaNative_setFileOverlay(JNIEnv* env, jobject, jobjectArray originals,
                                                     jobjectArray replacements) {
    std::vector<std::pair<std::string, std::string>> mapping;
    const jsize count = (originals != nullptr && replacements != nullptr)
                            ? std::min(env->GetArrayLength(originals),
                                       env->GetArrayLength(replacements))
                            : 0;
    for (jsize i = 0; i < count; ++i) {
        auto original = static_cast<jstring>(env->GetObjectArrayElement(originals, i));
        auto replacement = static_cast<jstring>(env->GetObjectArrayElement(replacements, i));
        mapping.emplace_back(Utf(env, original), Utf(env, replacement));
        if (original != nullptr) {
            env->DeleteLocalRef(original);
        }
        if (replacement != nullptr) {
            env->DeleteLocalRef(replacement);
        }
    }
    tessella::engine::mods::SetFileOverlay(std::move(mapping));
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_engine_TessellaNative_setPatches(JNIEnv* env, jobject, jobjectArray mods,
                                                 jobjectArray libraries, jbooleanArray file_offsets,
                                                 jintArray addresses, jobjectArray finds,
                                                 jobjectArray replaces) {
    std::vector<tessella::engine::mods::Patch> patches;
    const jsize count = mods != nullptr ? env->GetArrayLength(mods) : 0;
    std::vector<jboolean> offsets(static_cast<std::size_t>(count));
    std::vector<jint> where(static_cast<std::size_t>(count));
    if (count > 0) {
        env->GetBooleanArrayRegion(file_offsets, 0, count, offsets.data());
        env->GetIntArrayRegion(addresses, 0, count, where.data());
    }
    for (jsize i = 0; i < count; ++i) {
        tessella::engine::mods::Patch patch;
        auto mod = static_cast<jstring>(env->GetObjectArrayElement(mods, i));
        auto library = static_cast<jstring>(env->GetObjectArrayElement(libraries, i));
        auto find = static_cast<jbyteArray>(env->GetObjectArrayElement(finds, i));
        auto replace = static_cast<jbyteArray>(env->GetObjectArrayElement(replaces, i));
        patch.mod = Utf(env, mod);
        patch.library = Utf(env, library);
        patch.file_offset = offsets[static_cast<std::size_t>(i)] != JNI_FALSE;
        patch.address = static_cast<std::uint32_t>(where[static_cast<std::size_t>(i)]);
        patch.find = Bytes(env, find);
        patch.replace = Bytes(env, replace);
        patches.push_back(std::move(patch));
        env->DeleteLocalRef(mod);
        env->DeleteLocalRef(library);
        if (find != nullptr) {
            env->DeleteLocalRef(find);
        }
        env->DeleteLocalRef(replace);
    }
    tessella::engine::mods::SetPatches(std::move(patches));
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_engine_TessellaNative_flush(JNIEnv*, jobject) {
    tessella::engine::Flush();
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_tessella_engine_TessellaNative_statsJson(JNIEnv* env, jobject) {
    return env->NewStringUTF(tessella::engine::StatsJson().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_tessella_engine_TessellaNative_modsReportJson(JNIEnv* env, jobject) {
    return env->NewStringUTF(tessella::engine::mods::ReportJson().c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_engine_TessellaNative_loadPlugins(JNIEnv* env, jobject, jobjectArray paths,
                                                     jstring package_name) {
    std::vector<std::string> list;
    const jsize count = paths != nullptr ? env->GetArrayLength(paths) : 0;
    for (jsize i = 0; i < count; ++i) {
        auto item = static_cast<jstring>(env->GetObjectArrayElement(paths, i));
        if (item == nullptr) continue;
        std::string path = Utf(env, item);
        if (!path.empty()) {
            list.emplace_back(std::move(path));
        }
        env->DeleteLocalRef(item);
    }
    tessella::engine::hooks::LoadPlugins(list, Utf(env, package_name));
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_tessella_engine_TessellaNative_hooksReportJson(JNIEnv* env, jobject) {
    return env->NewStringUTF(tessella::engine::hooks::ReportJson().c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_dev_tessella_engine_TessellaNative_beginSessionReport(JNIEnv* env, jobject,
                                                           jstring package_name,
                                                           jstring execution_mode,
                                                           jstring cache_dir) {
    tessella::engine::report::BeginSession(Utf(env, package_name), Utf(env, execution_mode),
                                           Utf(env, cache_dir));
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_tessella_engine_TessellaNative_writeSessionReport(JNIEnv* env, jobject,
                                                           jstring exit_reason,
                                                           jstring java_exception) {
    const std::string json =
        tessella::engine::report::WriteSessionReport(Utf(env, exit_reason), Utf(env, java_exception));
    return env->NewStringUTF(json.c_str());
}
