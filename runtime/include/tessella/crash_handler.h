#pragma once

#include <csetjmp>
#include <cstddef>

namespace tessella {

class A32Machine;

// Reports a host signal (SIGILL/SIGSEGV/SIGBUS/SIGFPE) with the guest register
// file and with the host mapping the fault came from, so a crash names the
// instruction and the module instead of leaving two anonymous addresses.
//
// The handler does not own the process: it reports and then hands the fault to
// the action that was installed before it. ART recovers from the faults a
// device recovers from -- an implicit null check in compiled Java is a
// NullPointerException there, a stack overflow is a StackOverflowError -- and
// that has to keep working inside the container. Installed once per process.
void InstallCrashHandler();

// The machine the calling thread is running. Guest threads own their machine,
// so a signal there has to read that one, not the main thread's.
void SetCrashMachine(A32Machine* machine);

// Asks the next JIT block boundary to report the guest pc. A guest that spins
// in its own code never reaches an import, so the import trail cannot say where
// it is; this samples the machine without stopping it.
void RequestGuestSample();

// Prints a host stack for every thread of the process. A guest that spins
// inside the JIT or an import never reaches a guest pc that says anything, but
// the host stack still names the import or the JIT entry it is under.
void DumpThreadStacks();
bool TakeGuestSample();

// Reads the container performs on guest memory can race with the guest itself
// unmapping the range (a loader freeing a buffer the renderer still draws):
// the page table says mapped while the host page is already PROT_NONE, and
// the copy would fault the whole container. A reader under a probe takes that
// fault instead: the crash handler unwinds to the active probe before it
// reports anything, and the reader drops the operation it could not finish.
void SetCrashArena(const void* base, std::size_t size);
void BeginGuestReadProbe(::sigjmp_buf* jump);
void EndGuestReadProbe();
bool CopyUnderGuestReadProbe(const void* src, void* dst, std::size_t length);

}  // namespace tessella
