// Checks guest read probes and StageClientIndices against repeated SIGSEGV
// faults on PROT_NONE host pages: sigsetjmp(..., 1) must keep SIGSEGV unblocked
// across consecutive faults, and StageClientIndices must drop the draw while
// returning false and staging valid client indices into a safe host buffer.
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <sys/mman.h>
#include <unistd.h>
#include <vector>

#include "armbat/crash_handler.h"
#include "armbat/guest_arena.h"
#include "armbat/hle.h"

namespace {

int failures = 0;

void Check(bool condition, const char* what) {
    printf("  %s %s\n", condition ? "ok  " : "FAIL", what);
    if (!condition) {
        ++failures;
    }
}

bool IsSigsegvBlocked() {
    sigset_t mask;
    sigemptyset(&mask);
    if (::sigprocmask(SIG_BLOCK, nullptr, &mask) != 0) {
        return true;
    }
    return sigismember(&mask, SIGSEGV) == 1;
}

}  // namespace

int main() {
    constexpr std::uint64_t kArenaBytes = 16u << 20;
    armbat::GuestArena arena(kArenaBytes);
    Check(arena.Ok(), "guest_arena reserved");
    if (!arena.Ok()) {
        return 1;
    }

    armbat::InstallCrashHandler();
    armbat::SetCrashArena(arena.Base(), static_cast<std::size_t>(arena.Size()));

    const long page_raw = ::sysconf(_SC_PAGESIZE);
    const std::size_t host_page = page_raw > 0 ? static_cast<std::size_t>(page_raw) : 4096;

    constexpr std::uint32_t kGoodAddr = 0x00100000;
    constexpr std::uint32_t kFaultAddr = 0x00200000;
    Check(arena.Map(kGoodAddr, host_page), "map readable guest page");
    Check(arena.Map(kFaultAddr, host_page), "map race-target guest page");

    const std::uint16_t kSampleIndices[] = {3, 1, 7, 2};
    std::memcpy(arena.Ptr(kGoodAddr), kSampleIndices, sizeof(kSampleIndices));

    // Simulate the guest race where the arena page table still reports mapped
    // while the host page has already been flipped to PROT_NONE.
    Check(::mprotect(arena.Ptr(kFaultAddr), host_page, PROT_NONE) == 0,
          "flip host page to PROT_NONE");

    std::uint8_t scratch[16] = {};
    for (int round = 0; round < 5; ++round) {
        const bool ok =
            armbat::CopyUnderGuestReadProbe(arena.Ptr(kFaultAddr), scratch, sizeof(scratch));
        Check(!ok, "CopyUnderGuestReadProbe catches fault and returns false");
        Check(!IsSigsegvBlocked(), "SIGSEGV remains unblocked after probe unwind");
    }

    std::vector<std::byte> staged;
    std::uint64_t max_index = 99;
    Check(!armbat::StageClientIndices(arena, kFaultAddr, 4, 0x1403 /* GL_UNSIGNED_SHORT */,
                                      &staged, &max_index),
          "StageClientIndices drops faulted draw by returning false");
    Check(staged.empty(), "StageClientIndices clears staging buffer on fault");
    Check(!IsSigsegvBlocked(), "SIGSEGV remains unblocked after StageClientIndices fault");

    Check(armbat::StageClientIndices(arena, kGoodAddr, 4, 0x1403 /* GL_UNSIGNED_SHORT */,
                                     &staged, &max_index),
          "StageClientIndices succeeds on valid indices after repeated faults");
    Check(max_index == 7 && staged.size() == sizeof(kSampleIndices) &&
              std::memcmp(staged.data(), kSampleIndices, sizeof(kSampleIndices)) == 0,
          "StageClientIndices copies exact bytes and computes max_index");

    std::uint16_t copied[4] = {};
    Check(armbat::CopyUnderGuestReadProbe(arena.Ptr(kGoodAddr), copied, sizeof(copied)) &&
              std::memcmp(copied, kSampleIndices, sizeof(kSampleIndices)) == 0,
          "CopyUnderGuestReadProbe reads valid memory after 6 faults");

    ::mprotect(arena.Ptr(kFaultAddr), host_page, PROT_READ | PROT_WRITE);
    armbat::SetCrashArena(nullptr, 0);
    printf("\n%d failure(s)\n", failures);
    return failures == 0 ? 0 : 1;
}
