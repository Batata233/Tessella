#include "tessella/dynamic_loader.h"

#include <android/log.h>

#include "tessella/log.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iterator>
#include <string>
#include <utility>
#include <vector>

#include "tessella/a32_machine.h"
#include "tessella/guest_arena.h"
#include "tessella/guest_modules.h"
#include "tessella/hle.h"

namespace tessella {
namespace {

constexpr std::uint32_t kBaseStep = 0x00100000;  // 1 MiB between modules
constexpr std::size_t kMaxImage = 256u << 20;
constexpr std::uint32_t kPageSize = 4096;

// Handles that are not guest addresses. dlsym accepts both, and the virtual one
// stands for the libraries the host provides (libc.so, libm.so, ...) rather than
// for one loaded image.
constexpr std::uint32_t kGlobalHandle = 0xFFFFFFFEu;   // dlopen(NULL)
constexpr std::uint32_t kVirtualHandle = 0xFFFFFFFDu;  // libc.so and friends

std::uint32_t AlignUp(std::uint32_t value) {
    return (value + kPageSize - 1) & ~(kPageSize - 1);
}

std::string Basename(std::string_view path) {
    const std::size_t slash = path.find_last_of('/');
    return std::string(slash == std::string_view::npos ? path : path.substr(slash + 1));
}

// dl_unwind_find_exidx is a process-wide service in bionic, not a method of one
// loader: the guest's unwinder asks for it from whatever thread throws. Keeping
// the answer in a table of its own means the unwinder keeps working no matter
// what happens to the loader's library list, and it can never be asked for a
// module whose exidx has not been published yet.
struct ExidxEntry {
    std::uint32_t base;
    std::uint32_t size;
    std::uint32_t exidx;
    std::uint32_t count;
};

constexpr std::size_t kMaxExidx = 64;
ExidxEntry g_exidx[kMaxExidx];
std::atomic<std::size_t> g_exidx_count{0};
std::mutex g_exidx_mutex;

void PublishExidx(const LoadedLibrary& library) {
    if (library.exidx == 0 || library.exidx_count == 0) {
        TESSELLA_LOG_WARN("Tessella",
                            "exidx: '%s' base=0x%08x has no .ARM.exidx, exceptions "
                            "cannot cross it",
                            library.soname.c_str(), library.base);
        return;
    }
    const std::lock_guard lock(g_exidx_mutex);
    const std::size_t index = g_exidx_count.load(std::memory_order_relaxed);
    if (index >= kMaxExidx) {
        return;
    }
    g_exidx[index] = ExidxEntry{library.base, library.image_size, library.exidx,
                                library.exidx_count};
    g_exidx_count.store(index + 1, std::memory_order_release);
    TESSELLA_LOG_INFO("Tessella",
                        "exidx: '%s' base=0x%08x size=0x%08x table=0x%08x entries=%u (n=%zu)",
                        library.soname.c_str(), library.base, library.image_size, library.exidx,
                        library.exidx_count, index + 1);
}

}  // namespace

namespace {

// The Gameloft DRM offline compatibility of the container (see the app's
// GuestLicense): the switches live here because the patches are applied
// while the loader maps the archive's libraries.
std::atomic<bool> g_license_compat{false};
std::atomic<bool> g_native_start_patched{false};

std::uint32_t ReadWord(const GuestArena& arena, std::uint32_t address) {
    std::uint32_t word = 0;
    std::memcpy(&word, arena.Ptr(address), sizeof(word));
    return word;
}

// The library text stays read-only on the host, mirroring the guest's
// protection -- the mods' write path uses the same helper. The enclosing host
// page opens for writing only for the copy and goes back to its aggregate
// protection afterwards.
bool WriteWord(GuestArena& arena, std::uint32_t address, std::uint32_t word) {
    return arena.WriteProtected(address, &word, sizeof(word));
}

// The exact instruction shapes the examined builds (N.O.V.A. 3 and the 9mm
// HD family) carry at the native start gate, relative to the gate function:
//   +0x24  cmp r0, #0        e3500000   -- the server state's first field
//   +0x28  beq <exit>        0a00001c   -- the process-down branch
//   +0x2c  ldr r0, [r0]      e5900000   -- the state's element count
//   +0x38  mov r2, #1        e3a02001   -- the success path's array head
//   +0x3c  str r2, [r0]      e5802000
// and the `bl` into the debug log that opens the Java callback block:
//   +0x58  bl <log>          0b......
bool IsArmNop(std::uint32_t word) {
    return word == 0xe1a00000u || word == 0xe320f000u;
}

bool MatchNativeStartGate(const GuestArena& arena, std::uint32_t gate) {
    const std::uint32_t w24 = ReadWord(arena, gate + 0x24);
    const std::uint32_t w28 = ReadWord(arena, gate + 0x28);
    const std::uint32_t w2c = ReadWord(arena, gate + 0x2c);
    const std::uint32_t w38 = ReadWord(arena, gate + 0x38);
    const std::uint32_t w3c = ReadWord(arena, gate + 0x3c);
    const std::uint32_t w58 = ReadWord(arena, gate + 0x58);
    return (w24 == 0xe3500000u || w24 == 0xe3550000u) &&
           (w28 == 0x0a00001cu || IsArmNop(w28)) &&
           (w2c == 0xe5900000u || IsArmNop(w2c)) &&
           w38 == 0xe3a02001u &&
           (w3c == 0xe5802000u || IsArmNop(w3c)) &&
           (w58 & 0x0f000000u) == 0x0b000000u;
}

// The `pop` matching the gate's `push` at +0x04 (`{r4, lr}` on standard
// Gameloft builds, `{r4, r5, r6, lr}` on pre-NOP'd variants like libCopStory.so).
std::uint32_t FindNativeStartEpilogue(const GuestArena& arena, std::uint32_t gate,
                                      std::uint32_t end) {
    const std::uint32_t prologue = ReadWord(arena, gate + 0x04);
    const std::uint32_t expected_pop =
        (prologue & 0xffff0000u) == 0xe92d0000u
            ? (0xe8bd0000u | (prologue & 0x0000ffffu))
            : 0xe8bd4010u;
    for (std::uint32_t offset = 0x5c; gate + offset + 4 <= end; offset += 4) {
        // The scan window may run past the mapped image on a short library:
        // never read a word the arena does not own.
        if (!arena.IsMapped(gate + offset, 4)) {
            break;
        }
        if (ReadWord(arena, gate + offset) == expected_pop) {
            return gate + offset;
        }
    }
    return 0;
}

// Newer Gameloft ANMP builds (e.g. TASM 2) inline the native start gate inside
// `GameInstaller_nativeStart` directly and allocate two lock-pointer arrays:
//   +0x04  push {r3, r4, r5, lr}   e92d4038
//   +0x1c  cmp r3, #0              e3530000
//   +0x20  beq <exit>              0a......
//   +0x30  cmp r2, #0              e3520000
//   +0x34  beq <exit>              0a......
//   +0x38  ldr r0, [r3]            e5930000
//   +0x3c  ldr r5, [r2]            e5925000
//   +0x40  lsl r0, r0, #2          e1a00100
//   +0x50  lsl r0, r5, #2          e1a00105
//   +0x6c  mov r2, #1              e3a02001
//   +0x70  str r2, [r3]            e5832000
//   +0x78  str r2, [r4]            e5842000
//   +0x80  str r3, [r1]            e5813000
//   +0x84  bl <log>                0b......
bool MatchInlineDualLockStartGate(const GuestArena& arena, std::uint32_t entry) {
    if (!arena.IsMapped(entry, 0x90)) {
        return false;
    }
    return ReadWord(arena, entry + 0x04) == 0xe92d4038u &&
           ReadWord(arena, entry + 0x1c) == 0xe3530000u &&
           (ReadWord(arena, entry + 0x20) & 0xff000000u) == 0x0a000000u &&
           ReadWord(arena, entry + 0x30) == 0xe3520000u &&
           (ReadWord(arena, entry + 0x34) & 0xff000000u) == 0x0a000000u &&
           ReadWord(arena, entry + 0x38) == 0xe5930000u &&
           ReadWord(arena, entry + 0x3c) == 0xe5925000u &&
           ReadWord(arena, entry + 0x40) == 0xe1a00100u &&
           ReadWord(arena, entry + 0x50) == 0xe1a00105u &&
           ReadWord(arena, entry + 0x6c) == 0xe3a02001u &&
           ReadWord(arena, entry + 0x70) == 0xe5832000u &&
           ReadWord(arena, entry + 0x78) == 0xe5842000u &&
           ReadWord(arena, entry + 0x80) == 0xe5813000u &&
           (ReadWord(arena, entry + 0x84) & 0x0f000000u) == 0x0b000000u;
}

    // Compact optimized Gameloft nativeStart gate (e.g. Gangstar Rio):
    //   +0x00  push {r4, lr}      e92d4010
    //   +0x18  cmp r0, #0         e3500000
    //   +0x1c  beq <exit>         0a......
    //   +0x20  ldr r0, [r0]       e5900000
    //   +0x24  lsl r0, r0, #2     e1a00100
    //   +0x58  mov r4, #1         e3a04001
    //   +0x5c  str r4, [r1]       e5814000
    //   +0x60  str r1, [lr]       e58e1000
    //   +0x78  pop {r4, pc}       e8bd8010
    bool MatchCompactNativeStartGate(const GuestArena& arena, std::uint32_t gate) {
        if (!arena.IsMapped(gate, 0x7cu)) {
            return false;
        }
        return ReadWord(arena, gate + 0x00u) == 0xe92d4010u &&
               ReadWord(arena, gate + 0x18u) == 0xe3500000u &&
               (ReadWord(arena, gate + 0x1cu) & 0xff000000u) == 0x0a000000u &&
               ReadWord(arena, gate + 0x20u) == 0xe5900000u &&
               ReadWord(arena, gate + 0x24u) == 0xe1a00100u &&
               ReadWord(arena, gate + 0x58u) == 0xe3a04001u &&
               ReadWord(arena, gate + 0x5cu) == 0xe5814000u &&
               ReadWord(arena, gate + 0x60u) == 0xe58e1000u &&
               ReadWord(arena, gate + 0x78u) == 0xe8bd8010u;
    }

    // The JNI wrapper of the installer's native start gate; the plain `nativeStart`
// symbol is not distinctive enough to key on.
constexpr std::string_view kNativeStartExport = "_GameInstaller_nativeStart";

}  // namespace

// Patches one library's native start gate in place; true when the gate was
// found and patched. `name` is the export the entry belongs to: only the
// installer's native start wrapper keys on, every other export is skipped
// silently. The library text is read-only on the host, so each word opens
// its page for the copy and restores the protection it had (WriteWord).
// `machine`, when the caller has one, drops any translated block over the
// patched window -- the container's bulk load patches after the library's
// initializers have run, so a block could in theory already be cached.
bool PatchNativeStartGateAt(std::uint32_t entry, std::string_view name,
                            const std::string& soname, GuestArena& arena,
                            A32Machine* machine) {
    if (name.size() < kNativeStartExport.size() ||
        name.compare(name.size() - kNativeStartExport.size(), kNativeStartExport.size(),
                     kNativeStartExport) != 0) {
        return false;
    }
    if (!arena.IsMapped(entry, 4)) {
        return false;
    }
    const std::uint32_t first = ReadWord(arena, entry);
    if ((first & 0x0f000000u) != 0x0a000000u) {
        if (!MatchInlineDualLockStartGate(arena, entry)) {
            return false;
        }
        // NOP both null-state branches, seed both allocation counts to 1, and
        // return right after both lock-pointer arrays are populated (skipping
        // the Java callback through the uninitialized server JNI state).
        // When the two global lock-pointer slots sit 8 bytes apart
        // (`slot2 - slot1 == 8`, e.g. 0x13b7b34 & 0x13b7b3c in libtasm2.so),
        // the paired DRM-allow lock pointers sit immediately before each slot
        // (`slot1 - 4` and `slot2 - 4`, poisoned with 0x42424242 offline);
        // populate those paired slots with the freshly allocated buffers too.
        bool populate_paired = false;
        if (arena.IsMapped(entry + 0xdc, 8)) {
            const std::int32_t off1 = static_cast<std::int32_t>(ReadWord(arena, entry + 0xdc));
            const std::int32_t off2 = static_cast<std::int32_t>(ReadWord(arena, entry + 0xe0));
            const std::uint32_t slot1 = entry + 0x54u + 8u + static_cast<std::uint32_t>(off1);
            const std::uint32_t slot2 = entry + 0x74u + 8u + static_cast<std::uint32_t>(off2);
            populate_paired = (slot2 - slot1 == 8u);
        }
        bool ok = WriteWord(arena, entry + 0x20, 0xe1a00000u) &&
                  WriteWord(arena, entry + 0x34, 0xe1a00000u) &&
                  WriteWord(arena, entry + 0x38, 0xe3a00001u) &&
                  WriteWord(arena, entry + 0x3c, 0xe3a05001u);
        if (ok && populate_paired) {
            // +0x84 (replaces `bl log`): str r3, [r1, #-4]  -> *(slot2 - 4) = buf2
            // +0x88:                     str r4, [r1, #-12] -> *(slot1 - 4) = buf1
            // +0x8c:                     pop {r3, r4, r5, pc}
            ok = WriteWord(arena, entry + 0x84, 0xe5013004u) &&
                 WriteWord(arena, entry + 0x88, 0xe501400cu) &&
                 WriteWord(arena, entry + 0x8c, 0xe8bd8038u);
        } else if (ok) {
            ok = WriteWord(arena, entry + 0x88, 0xe8bd8038u);
        }
        if (!ok) {
            TESSELLA_LOG_WARN("Tessella",
                            "license compat: '%s' inline gate 0x%08x could not be written; "
                            "leaving it alone",
                            soname.c_str(), entry);
            return false;
        }
        if (machine != nullptr) {
            machine->InvalidateCacheRange(entry, 0x90);
        }
        g_native_start_patched.store(true, std::memory_order_release);
        TESSELLA_LOG_INFO("Tessella",
                        "license compat: inline dual-lock native start gate patched in '%s' "
                        "(entry=0x%08x)",
                        soname.c_str(), entry);
        return true;
    }
    std::int32_t imm = static_cast<std::int32_t>(first << 8) >> 8;
    const std::uint32_t gate = entry + 8 + static_cast<std::uint32_t>(imm * 4);
    // A generous image bound: the six gate words are matched exactly below
    // before anything is written and the epilogue scan keeps a tight window of
    // its own, so a caller that does not carry the image size can still call
    // this safely (the container's startup load maps through the guest linker
    // and has no LoadedLibrary to hand).
    const std::uint32_t end = entry + (1u << 25);
    if (gate + 0x7cu <= end && MatchCompactNativeStartGate(arena, gate)) {
        // NOP the null-state exit branch, seed count = 1, and return right
        // after storing the allocated lock buffer (skipping the JNI callback
        // through the uninitialized server environment at +0x64..+0x74).
        const bool ok = WriteWord(arena, gate + 0x1cu, 0xe1a00000u) &&
                        WriteWord(arena, gate + 0x20u, 0xe3a00001u) &&
                        WriteWord(arena, gate + 0x64u, 0xe8bd8010u);
        if (!ok) {
            TESSELLA_LOG_WARN("Tessella",
                            "license compat: '%s' compact gate 0x%08x could not be written; "
                            "leaving it alone",
                            soname.c_str(), gate);
            return false;
        }
        if (machine != nullptr) {
            machine->InvalidateCacheRange(gate, 0x7cu);
        }
        g_native_start_patched.store(true, std::memory_order_release);
        TESSELLA_LOG_INFO("Tessella",
                        "license compat: compact native start gate patched in '%s' "
                        "(gate=0x%08x)",
                        soname.c_str(), gate);
        return true;
    }
    if (gate + 0x5c > end || !arena.IsMapped(gate, 0x5c) ||
        !MatchNativeStartGate(arena, gate)) {
        TESSELLA_LOG_WARN("Tessella",
                        "license compat: '%s' exports a native start gate whose "
                        "shape is not the known one (0x%08x); leaving it alone",
                        soname.c_str(), entry);
        return false;
    }
    const std::uint32_t epilogue =
        FindNativeStartEpilogue(arena, gate, std::min(end, gate + 0x400u));
    if (epilogue == 0) {
        TESSELLA_LOG_WARN("Tessella",
                        "license compat: '%s' gate 0x%08x has no epilogue to skip "
                        "the callback to; leaving it alone",
                        soname.c_str(), gate);
        return false;
    }
    const std::uint32_t load_got = ReadWord(arena, gate + 0x14);
    const bool has_license_slot =
        (load_got & 0xfffff000u) == 0xe59f3000u && (load_got & 0xfffu) >= 0x44u &&
        ReadWord(arena, gate + 0x18) == 0xe08f4004u &&
        ReadWord(arena, gate + 0x1c) == 0xe7943003u && epilogue >= gate + 0x68u;

    const std::int64_t jump =
        has_license_slot
            ? (static_cast<std::int64_t>(epilogue) - static_cast<std::int64_t>(gate) - 0x6cu) / 4
            : (static_cast<std::int64_t>(epilogue) - static_cast<std::int64_t>(gate) - 0x60) / 4;
    if (jump < -(1ll << 23) || jump >= (1ll << 23)) {
        TESSELLA_LOG_WARN("Tessella",
                        "license compat: '%s' gate 0x%08x epilogue out of branch "
                        "range; leaving it alone",
                        soname.c_str(), gate);
        return false;
    }
    // +0x28: the branch to the exit block becomes a nop -- the gate falls
    // through to the success path whatever the server state holds.
    // +0x2c: the count load becomes a constant one, so the success path
    // allocates the one-element array the game's GL init dereferences.
    // +0x58: jump over the Java callback block to the epilogue; when the gate
    // loaded its LicenseCheck GOT slot at +0x14..+0x1c, also populate that
    // slot with the freshly allocated buffer in r3 before jumping so native
    // GL init checks (BackStab HD / Spider-Man HD) see non-null LicenseCheck.
    bool ok = WriteWord(arena, gate + 0x28, 0xe1a00000u) &&
              WriteWord(arena, gate + 0x2c, 0xe3a00001u);
    if (ok && IsArmNop(ReadWord(arena, gate + 0x3c))) {
        ok = WriteWord(arena, gate + 0x3c, 0xe5802000u);
    }
    if (ok && has_license_slot) {
        const std::uint32_t imm12 = (load_got & 0xfffu) - 0x44u;
        ok = WriteWord(arena, gate + 0x58, 0xe59f2000u | imm12) &&
             WriteWord(arena, gate + 0x5c, 0xe7942002u) &&
             WriteWord(arena, gate + 0x60, 0xe5823000u) &&
             WriteWord(arena, gate + 0x64,
                       0xea000000u | (static_cast<std::uint32_t>(jump) & 0x00ffffffu));
    } else if (ok) {
        ok = WriteWord(arena, gate + 0x58,
                       0xea000000u | (static_cast<std::uint32_t>(jump) & 0x00ffffffu));
    }
    if (!ok) {
        TESSELLA_LOG_WARN("Tessella",
                        "license compat: '%s' gate 0x%08x could not be written; "
                        "leaving it alone",
                        soname.c_str(), gate);
        return false;
    }
    if (machine != nullptr) {
        machine->InvalidateCacheRange(gate, has_license_slot ? 0x68 : 0x60);
    }
    g_native_start_patched.store(true, std::memory_order_release);
    TESSELLA_LOG_INFO("Tessella",
                    "license compat: native start gate patched in '%s' "
                    "(gate=0x%08x epilogue=0x%08x)",
                    soname.c_str(), gate, epilogue);
    return true;
}

namespace {

// The DynamicLoader::Open path: every export of the freshly mapped library,
// the gate wrapper among them.
bool PatchNativeStartGate(const LoadedLibrary& library, const Elf32Loader& loader,
                          GuestArena& arena, A32Machine& machine) {
    for (const auto& entry : loader.Exports(library)) {
        if (PatchNativeStartGateAt(entry.second, entry.first, library.soname, arena,
                                   &machine)) {
            return true;
        }
    }
    return false;
}

}  // namespace

void SetLicenseCompatPatches(bool enabled) {
    g_license_compat.store(enabled, std::memory_order_release);
    // A fresh launch must not inherit the previous one's answer: the query
    // the Java hand-over asks is only true once this launch's loader has
    // patched a gate.
    g_native_start_patched.store(false, std::memory_order_release);
}

bool LicenseCompatEnabled() {
    return g_license_compat.load(std::memory_order_acquire);
}

// The offline license flow never runs the installer's server round-trip, so
// the engine's "licence checked" flag stays zero and its zero path writes
// through lock pointers only that flow fills (N.O.V.A. 3's GL2JNILib_init
// crashes on both: *lockPointer4 = 1 and (*lockPointer3)++). Under the
// compat switch the container seeds the flag the way a passed check leaves
// it, keyed on the exported symbol name and only while it still reads zero,
// so a real check's answer is never overwritten.
bool SeedLicenseCompatWord(GuestArena& arena, std::uint32_t address,
                           std::string_view name, std::uint32_t value) {
    if (!LicenseCompatEnabled() || address == 0 || !arena.IsMapped(address, 4)) {
        return false;
    }
    if (ReadWord(arena, address) != 0) {
        return false;
    }
    if (!WriteWord(arena, address, value)) {
        return false;
    }
    const std::string label(name);
    TESSELLA_LOG_INFO("Tessella", "license compat: seeded '%s' 0x%08x = %u (was 0)",
                    label.c_str(), address, value);
    return true;
}

bool LicenseNativeStartPatched() {
    return g_native_start_patched.load(std::memory_order_acquire);
}

DynamicLoader::DynamicLoader(A32Machine& machine, GuestArena& arena, Elf32Loader& loader,
                             std::uint32_t first_base)
    : machine_(machine), arena_(arena), loader_(loader), next_base_(first_base) {}

std::uint32_t DynamicLoader::Open(const std::string& host_path, A32Machine& machine,
                                  std::string* error) {
    const std::string basename = Basename(host_path);
    std::vector<std::uint8_t> image;
    std::uint32_t handle = 0;
    std::uint32_t image_size = 0;
    long long map_ms = 0;
    long long init_ms = 0;

    {
        // The whole lookup-and-map sequence is serialised: two threads opening a
        // library at the same time would otherwise be handed the same base. The
        // mutex is recursive because Load() resolves imports through Resolve().
        const std::lock_guard lock(mutex_);
        for (const LoadedLibrary& existing : libraries_) {
            if (existing.path == host_path ||
                (!basename.empty() && existing.soname == basename)) {
                return existing.base;  // dlopen of the same module maps it once
            }
        }
        if (loader_.IsHostLibrary(host_path) || loader_.IsHostLibrary(basename)) {
            return kVirtualHandle;
        }

        std::ifstream file(host_path, std::ios::binary | std::ios::ate);
        if (!file) {
            if (error) *error = "cannot open '" + host_path + "'";
            return 0;
        }
        // Ask for the size first. Reading through istreambuf_iterator would pull
        // the entire file into memory before the size check could reject it.
        const std::streamoff length = file.tellg();
        if (length <= 0 || static_cast<std::uint64_t>(length) > kMaxImage) {
            if (error) *error = "unusable image size for '" + host_path + "'";
            return 0;
        }
        file.seekg(0, std::ios::beg);
        image.resize(static_cast<std::size_t>(length));
        if (!file.read(reinterpret_cast<char*>(image.data()), static_cast<std::streamsize>(length))) {
            if (error) *error = "cannot read '" + host_path + "'";
            return 0;
        }

        const auto map_started = std::chrono::steady_clock::now();
        auto library = loader_.Load(image.data(), image.size(), next_base_, error);
        if (!library) {
            return 0;
        }
        map_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                     std::chrono::steady_clock::now() - map_started)
                     .count();        library->path = host_path;

        TESSELLA_LOG_INFO("Tessella",
                            "map %s base=0x%08x size=0x%x init=0x%08x", library->soname.c_str(),
                            library->base, library->image_size, library->init_array);

        handle = library->base;
        image_size = library->image_size;
        // The image is visible before its initializers run: a constructor that
        // throws asks the unwinder for its own .ARM.exidx, and the unwinder can
        // only answer for libraries it already knows.
        next_base_ += ((library->image_size + kBaseStep - 1) / kBaseStep) * kBaseStep;
        libraries_.push_back(std::move(*library));
        TESSELLA_LOG_INFO("Tessella",
                            "loader %p: pushed '%s' base=0x%08x n=%zu", static_cast<void*>(this),
                            libraries_.back().soname.c_str(), libraries_.back().base,
                            libraries_.size());
        PublishExidx(libraries_.back());
        // A library that a later DT_NEEDED names has to be recognised by name.
        loader_.AddVirtualLibrary(libraries_.back().soname);
        // The Gameloft DRM offline patches land before the initializers run:
        // the gate is guest code that no initializer calls, and a patch after
        // that point could race a thread already executing the image.
        if (g_license_compat.load(std::memory_order_acquire) &&
            PatchNativeStartGate(libraries_.back(), loader_, arena_, machine_)) {
            g_native_start_patched.store(true, std::memory_order_release);
        }
    }

    // Initializers run outside the lock: a constructor may call dlopen itself,
    // and the nested load would deadlock on a non-recursive mutex held for the
    // whole call. Work on a copy: the container may grow while they run.
    LoadedLibrary snapshot;
    {
        const std::lock_guard lock(mutex_);
        for (const LoadedLibrary& loaded : libraries_) {
            if (loaded.base == handle) {
                snapshot = loaded;
                break;
            }
        }
    }
    //
    // dlopen arrives as an HLE call, i.e. while the guest is executing. A nested
    // call is mandatory there: dynarmic refuses to re-enter a running Jit.
    A32Machine& target = machine.Executing() ? machine : machine_;
    std::string init_error;
    const auto init_started = std::chrono::steady_clock::now();
    const bool initializers_ok = loader_.RunInitializers(target, snapshot, &init_error);
    init_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                  std::chrono::steady_clock::now() - init_started)
                  .count();
    TESSELLA_LOG_INFO("Tessella", "load: '%s' map=%lld ms init=%lld ms",
                        snapshot.soname.c_str(), map_ms, init_ms);
    if (!initializers_ok) {
        // Remove the image that failed, not "whatever is last": a constructor may
        // have opened another module before it faulted.
        {
            const std::lock_guard lock(mutex_);
            TESSELLA_LOG_WARN("Tessella", "loader %p: erasing failed image base=0x%08x",
                                static_cast<void*>(this), handle);
            for (auto it = libraries_.begin(); it != libraries_.end(); ++it) {
                if (it->base == handle) {
                    libraries_.erase(it);
                    break;
                }
            }
        }
        arena_.Unmap(handle, AlignUp(image_size));
        if (error) *error = init_error;
        return 0;
    }

    return handle;
}

std::uint32_t DynamicLoader::OpenEmbedded(const void* image, std::size_t size,
                                          const std::string& soname, std::string* error) {
    const std::lock_guard lock(mutex_);
    auto library = loader_.Load(image, size, next_base_, error);
    if (!library) {
        return 0;
    }
    library->soname = soname;
    next_base_ += ((library->image_size + kBaseStep - 1) / kBaseStep) * kBaseStep;
    const std::uint32_t handle = library->base;
    libraries_.push_back(std::move(*library));
    TESSELLA_LOG_INFO("Tessella",
                        "loader %p: pushed '%s' base=0x%08x n=%zu", static_cast<void*>(this),
                        libraries_.back().soname.c_str(), libraries_.back().base,
                        libraries_.size());
    PublishExidx(libraries_.back());
    // These images never go through the kernel's mmap, so nothing else would
    // register them: without this a thread parked in a lent context reports a
    // bare `0x061013cc` instead of `libtessella_attach.so+0x13cc`.
    RegisterGuestModuleMapping(libraries_.back().base, libraries_.back().image_size, soname);
    loader_.AddVirtualLibrary(soname);
    return handle;
}

std::uint32_t DynamicLoader::Symbol(std::uint32_t handle, std::string_view name) const {
    if (handle == 0 || handle == kGlobalHandle || handle == kVirtualHandle ||
        handle == 0xFFFFFFFFu) {
        return Resolve(name);
    }
    const std::lock_guard lock(mutex_);
    for (const LoadedLibrary& library : libraries_) {
        if (library.base == handle) {
            return loader_.Sym(library, name);
        }
    }
    return 0;
}

std::uint32_t DynamicLoader::Resolve(std::string_view name) const {
    const std::lock_guard lock(mutex_);
    for (const LoadedLibrary& library : libraries_) {
        const std::uint32_t address = loader_.Sym(library, name);
        if (address != 0) {
            return address;
        }
    }
    return 0;
}

void DynamicLoader::RememberError(std::string message) {
    const std::lock_guard lock(mutex_);
    last_error_ = std::move(message);
}

void DynamicLoader::ForgetError() {
    const std::lock_guard lock(mutex_);
    last_error_.clear();
}

void DynamicLoader::RegisterFunctions(HleRegistry& registry) {
    registry.Add("dlopen", [this](HleCall& call) {
        if (call.Arg(0) == 0) {
            // dlopen(NULL): the global scope, not a file called "0".
            ForgetError();
            call.Return(kGlobalHandle);
            return;
        }
        std::string path;
        if (!call.ReadCString(call.Arg(0), path, 4096)) {
            RememberError("dlopen: path outside the guest image");
            call.Return(0);
            return;
        }
        std::string error;
        const std::uint32_t handle = Open(path, call.Machine(), &error);
        if (handle == 0) {
            const std::string message = error.empty() ? "dlopen failed" : error;
            RememberError(message);
            TESSELLA_LOG_ERROR("Tessella", "dlopen %s failed: %s", path.c_str(),
                                message.c_str());
        } else {
            ForgetError();
        }
        call.Return(handle);
    });

    registry.Add("dlsym", [this, &registry](HleCall& call) {
        std::string name;
        if (!call.ReadCString(call.Arg(1), name, 1024)) {
            RememberError("dlsym: name outside the guest image");
            call.Return(0);
            return;
        }
        std::uint32_t address = Symbol(call.Arg(0), name);
        if (address == 0) {
            // RTLD_DEFAULT and the virtual handles (libc.so, libm.so, ...) are
            // served by HLE, not by a loaded image.
            address = registry.Resolve(name);
        }
        if (address == 0) {
            RememberError("undefined symbol '" + name + "'");
        } else {
            ForgetError();
        }
        call.Return(address);
    });

    registry.Add("dlclose", [this](HleCall& call) {
        // Modules stay mapped: real programs occasionally keep pointers into a
        // "closed" library, and unmapping guest code from a live JIT cache is
        // not something we support yet.
        ForgetError();
        call.Return(0);
    });

    registry.Add("dlerror", [this, &registry](HleCall& call) {
        std::string message;
        {
            const std::lock_guard lock(mutex_);
            message.swap(last_error_);
        }
        if (message.empty()) {
            call.Return(0);
            return;
        }
        const std::uint32_t size = static_cast<std::uint32_t>(message.size() + 1);
        const std::uint32_t address = registry.AllocateData(size);
        if (address == 0) {
            call.Return(0);
            return;
        }
        if (!call.CopyOut(address, message.c_str(), size)) {
            registry.ReleaseData(address);
            call.Return(0);
            return;
        }
        if (error_address_ != 0) {
            registry.ReleaseData(error_address_);
        }
        error_address_ = address;
        call.Return(address);
    });

    // The ARM unwinder asks which module owns a program counter and gets back
    // that module's .ARM.exidx table. Without this answer no C++ exception can
    // cross a frame, because libunwind has nowhere to read the unwind opcodes
    // from.
    registry.Add("dl_unwind_find_exidx", [](HleCall& call) {
        const std::uint32_t pc = call.Arg(0);
        const std::lock_guard lock(g_exidx_mutex);
        const std::size_t count = g_exidx_count.load(std::memory_order_acquire);
        for (std::size_t index = 0; index < count; ++index) {
            const ExidxEntry& entry = g_exidx[index];
            if (pc < entry.base || pc - entry.base >= entry.size) {
                continue;
            }
            if (call.Arg(1) != 0) {
                const std::uint32_t entries = entry.count;
                call.CopyOut(call.Arg(1), &entries, sizeof(entries));
            }
            call.Return(entry.exidx);
            return;
        }
        if (call.Arg(1) != 0) {
            const std::uint32_t zero = 0;
            call.CopyOut(call.Arg(1), &zero, sizeof(zero));
        }
        call.Return(0);
    });
}

}  // namespace tessella
