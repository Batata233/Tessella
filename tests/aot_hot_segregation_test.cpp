// Native contract test for Block 5: per-thread .hot profile segregation
// (UnityMain vs __MONO__ isolation, 0 overhead on audio threads, default DynamicJit,
// precompiled exclusion, and TSHP v2 disk round-trip).
#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <string>
#include <unistd.h>
#include <unordered_set>
#include <vector>

#include "armbat/tessella_aot.h"

namespace {

int failures = 0;

void Check(bool condition, const char* what) {
    printf("  %s %s\n", condition ? "ok  " : "FAIL", what);
    if (!condition) {
        ++failures;
    }
}

bool Contains(const std::vector<std::uint32_t>& list, std::uint32_t value) {
    return std::find(list.begin(), list.end(), value) != list.end();
}

}  // namespace

int main() {
    printf("aot_hot_segregation_test\n");

    // 1. Default execution mode remains DynamicJit.
    Check(armbat::tessella::Mode() == armbat::tessella::ExecutionMode::DynamicJit,
          "default execution mode is DynamicJit");

    // 2. Thread role normalization and audio/aux exclusion.
    Check(armbat::tessella::NormalizeThreadRole("UnityMain") == "UnityMain",
          "UnityMain keeps exact role");
    Check(armbat::tessella::NormalizeThreadRole("__MONO__") == "__MONO__",
          "__MONO__ keeps exact role");
    Check(armbat::tessella::NormalizeThreadRole("GLThread 17") == "GLThread #",
          "GLThread 17 normalizes to GLThread #");
    Check(armbat::tessella::NormalizeThreadRole("GLThread 402") == "GLThread #",
          "GLThread 402 shares normalized role GLThread #");
    Check(armbat::tessella::IsAuxiliaryThreadName("FMOD mixer"),
          "FMOD mixer detected as auxiliary audio thread");
    Check(armbat::tessella::IsAuxiliaryThreadName("AudioTrack"),
          "AudioTrack detected as auxiliary audio thread");
    Check(armbat::tessella::IsAuxiliaryThreadName("OpenSL_Out"),
          "OpenSL_Out detected as auxiliary audio thread");
    Check(armbat::tessella::IsAuxiliaryThreadName("AAudioThread"),
          "AAudioThread detected as auxiliary audio thread");
    Check(!armbat::tessella::IsAuxiliaryThreadName("UnityMain"),
          "UnityMain is not auxiliary");
    Check(!armbat::tessella::IsAuxiliaryThreadName("__MONO__"),
          "__MONO__ is not auxiliary");

    // 3. Per-thread hot block segregation + precompiled exclusion + 0 audio overhead.
    armbat::tessella::ThreadHotProfile profile;
    const std::unordered_set<std::uint32_t> precompiled = {0x1000u};
    const std::vector<std::uint32_t> unity_blocks = {0x1000u, 0x2000u, 0x2011u};
    const std::vector<std::uint32_t> mono_blocks = {0x9000u, 0x9041u};
    const std::vector<std::uint32_t> audio_blocks = {0x5000u, 0x5010u};

    const std::size_t added_unity =
        armbat::tessella::RecordThreadHotBlocks(profile, "UnityMain", unity_blocks, precompiled);
    const std::size_t added_mono =
        armbat::tessella::RecordThreadHotBlocks(profile, "__MONO__", mono_blocks, precompiled);
    const std::size_t added_audio =
        armbat::tessella::RecordThreadHotBlocks(profile, "FMOD mixer", audio_blocks, precompiled);

    Check(added_unity == 2, "UnityMain recorded 2 lazy blocks and excluded precompiled 0x1000");
    Check(added_mono == 2, "__MONO__ recorded 2 lazy blocks");
    Check(added_audio == 0, "FMOD mixer audio thread recorded 0 blocks (0 overhead)");

    const auto sel_unity = armbat::tessella::SelectHotBlocksForThread(profile, "UnityMain");
    const auto sel_mono = armbat::tessella::SelectHotBlocksForThread(profile, "__MONO__");
    const auto sel_audio = armbat::tessella::SelectHotBlocksForThread(profile, "AudioTrack");

    Check(sel_unity.size() == 2 && Contains(sel_unity, 0x2000u) && Contains(sel_unity, 0x2011u) &&
              !Contains(sel_unity, 0x9000u) && !Contains(sel_unity, 0x1000u),
          "UnityMain selection contains only UnityMain lazy blocks (no __MONO__ bleed)");
    Check(sel_mono.size() == 2 && Contains(sel_mono, 0x9000u) && Contains(sel_mono, 0x9041u) &&
              !Contains(sel_mono, 0x2000u),
          "__MONO__ selection contains only __MONO__ blocks (no UnityMain bleed)");
    Check(sel_audio.empty(), "AudioTrack selects 0 precompile blocks");

    // 4. Disk round-trip preserves strict per-thread segregation.
    const std::string hot_file =
        "/data/local/tmp/tessella_hot_seg_test_" + std::to_string(::getpid()) + ".hot";
    Check(armbat::tessella::SaveThreadHotProfileFile(hot_file, profile),
          "SaveThreadHotProfileFile writes TSHP v2 file");

    armbat::tessella::ThreadHotProfile loaded;
    Check(armbat::tessella::LoadThreadHotProfileFile(hot_file, &loaded),
          "LoadThreadHotProfileFile reloads TSHP v2 file");
    ::unlink(hot_file.c_str());

    const auto reloaded_unity = armbat::tessella::SelectHotBlocksForThread(loaded, "UnityMain");
    const auto reloaded_mono = armbat::tessella::SelectHotBlocksForThread(loaded, "__MONO__");
    Check(reloaded_unity == sel_unity, "reloaded UnityMain hot profile matches exactly");
    Check(reloaded_mono == sel_mono, "reloaded __MONO__ hot profile matches exactly");

    printf("aot_hot_segregation_test: %d failure(s)\n", failures);
    return failures == 0 ? 0 : 1;
}
