#include "tessella/guest_signal.h"

#include <signal.h>
#include <cerrno>
#include <sys/syscall.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <ctime>
#include <map>
#include <thread>
#include <utility>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <vector>

#include <android/log.h>

#include "tessella/log.h"

#include "tessella/a32_machine.h"
#include "tessella/guest_arena.h"
#include "tessella/guest_modules.h"
#include "tessella/guest_pthread.h"
#include "tessella/trace.h"

namespace tessella {
namespace {

// A signal frame per thread. The page sits between the page the platform lended
// contexts use (0x00d00000) and the HLE stub region, which nothing else claims.
constexpr std::uint32_t kFrameBase = 0x00d80000;
constexpr std::uint32_t kFrameSlotSize = 0x800;
// A frame is taken per *delivery*, not per thread. A guest handler is guest
// code, so it reaches the safe point, and a pending signal -- a collector's
// suspend -- is delivered on top of it; the second delivery would memset the
// frame the first handler is still reading. That is not hypothetical: a fault
// handler that ran while a zeroed suspend frame landed on its slot resumed at
// pc=0 with every register and cpsr zeroed, which reads as a crash somewhere
// else entirely. One frame per live delivery removes the overlap whatever shape
// it takes, and a thread that exits can never leave a frame owned.
constexpr std::uint32_t kFrameSlots = A32Machine::Config::kProcessorLimit;
constexpr std::uint32_t kFrameWords = (kFrameSlots + 63) / 64;
constexpr std::uint32_t kFrameRegionEnd = 0x00e00000;  // HLE stubs start here
static_assert(kFrameBase + kFrameSlots * kFrameSlotSize <= kFrameRegionEnd,
              "signal frames must end before the HLE stub region");
constexpr std::uint32_t kUcontextOffset = 0x100;
constexpr std::uint32_t kUcontextSize = 0x400;

// The host signal that breaks a guest thread out of a blocking syscall. It has
// to be one the platform does not use for anything else and whose handler may
// return: SIGUSR2 is free on Android, SIGSEGV belongs to the JIT's fault path.
constexpr int kWakeupSignal = SIGUSR2;

constexpr std::uint32_t kSaSiginfo = 0x00000004u;
// SA_RESTART: the kernel restarts a slow syscall the handler interrupted instead
// of failing it with EINTR. It decides whether a parked wait may be ended.
constexpr std::uint32_t kSaRestart = 0x10000000u;
// SA_NODEFER: the handler runs with its own signal still deliverable. Without
// it a device blocks the signal being handled for the lifetime of the handler.
constexpr std::uint32_t kSaNodefer = 0x40000000u;
// SA_ONSTACK: the handler runs on the thread's alternate signal stack. Go's
// runtime installs every handler this way and checks where it landed.
constexpr std::uint32_t kSaOnstack = 0x08000000u;
constexpr std::uint32_t kSsOnstack = 1;
constexpr std::uint32_t kSsDisable = 2;
constexpr std::uint32_t kSsAutodisarm = 1u << 31;
constexpr std::uint32_t kMinSigstksz = 2048;

// The calling thread's alternate signal stack, as sigaltstack(2) keeps it per
// thread. A guest thread is one host thread for its whole life, and both the
// syscall and the delivery run on it.
struct AltStack {
    std::uint32_t sp = 0;
    std::uint32_t size = 0;
    bool enabled = false;
};
thread_local AltStack t_alt_stack;

bool OnAltStack(std::uint32_t sp) {
    const AltStack& alt = t_alt_stack;
    return alt.enabled && sp > alt.sp && sp <= alt.sp + alt.size;
}

// The stack a handler with these flags starts on, or 0 for the interrupted one.
std::uint32_t HandlerStackTop(std::uint32_t flags, std::uint32_t sp) {
    if ((flags & kSaOnstack) == 0 || !t_alt_stack.enabled || OnAltStack(sp)) {
        return 0;
    }
    return t_alt_stack.sp + t_alt_stack.size;
}
constexpr std::uint32_t kSigDfl = 0;
constexpr std::uint32_t kSigIgn = 1;
// si_code for a thread-directed signal sent with tkill; the guest's handlers
// only compare it against SI_USER/SI_TKILL.
constexpr std::uint32_t kSiTkill = static_cast<std::uint32_t>(-6);

struct Action {
    std::uint32_t handler = kSigDfl;
    std::uint32_t flags = 0;
    std::uint32_t restorer = 0;
    // sa_mask: signals the handler blocks while it runs. libmono's Boehm suspend
    // handler is installed with every signal in it, which is what keeps the
    // restart signal queued instead of running it inside the suspend handler.
    std::uint64_t mask = 0;
};

GuestArena* g_arena = nullptr;
std::mutex g_actions_mutex;
Action g_actions[65];
std::atomic<bool> g_ready{false};

void WakeupHandler(int) {
    // The syscall that was interrupted returns EINTR by itself. The guest signal
    // handler runs later, on the guest thread, at a safe point.
}

// The ARM32 siginfo_t and ucontext_t the guest's own C library and its runtime
// read. sigcontext is the kernel's, unchanged since ARMv7: three bookkeeping
// words, then r0-r10, fp, ip, sp, lr, pc, cpsr and the address that faulted.
// ucontext keeps it at 0x14, after the flags, the link and the stack.
constexpr std::uint32_t kUcMcontext = 0x14;
// siginfo_t: si_signo, si_errno, si_code, then the union; SIGSEGV fills
// _sigfault with the address that faulted.
constexpr std::uint32_t kSiSegv = 11;
constexpr std::uint32_t kSegvMaperr = 1;  // the page is not mapped at all
constexpr std::uint32_t kSegvAccerr = 2;  // the page exists, the access does not
constexpr std::uint32_t kThumbCpsr = 0x20;

std::atomic<std::uint64_t> g_frame_used[kFrameWords];

// Zero when every frame is in flight, which the caller reports instead of
// writing somewhere it does not own.
std::uint32_t AcquireFrame() {
    for (std::uint32_t word = 0; word < kFrameWords; ++word) {
        std::uint64_t current = g_frame_used[word].load(std::memory_order_relaxed);
        for (;;) {
            if (current == ~std::uint64_t{0}) {
                break;  // full: try the next word
            }
            const std::uint32_t bit = static_cast<std::uint32_t>(__builtin_ctzll(~current));
            if (g_frame_used[word].compare_exchange_weak(current, current | (1ull << bit),
                                                         std::memory_order_acq_rel,
                                                         std::memory_order_relaxed)) {
                return kFrameBase + (word * 64 + bit) * kFrameSlotSize;
            }
            // `current` now holds the value the exchange lost to; retry with it.
        }
    }
    return 0;
}

void ReleaseFrame(std::uint32_t frame) {
    const std::uint32_t slot = (frame - kFrameBase) / kFrameSlotSize;
    g_frame_used[slot / 64].fetch_and(~(1ull << (slot % 64)), std::memory_order_release);
}

// The register file of the thread the signal interrupted, in the layout of the
// kernel's struct sigcontext. Written for a fault and for an asynchronous
// signal alike: a handler that reads the stack pointer -- a collector's suspend
// handler does -- has to find a real one, not zero.
void WriteSigcontext(GuestArena& arena, std::uint32_t ucontext,
                     const std::uint32_t registers[16], std::uint32_t cpsr,
                     std::uint32_t fault_address) {
    std::uint32_t* const context =
        reinterpret_cast<std::uint32_t*>(arena.Ptr(ucontext + kUcMcontext));
    for (std::uint32_t index = 0; index <= 10; ++index) {
        context[3 + index] = registers[index];
    }
    context[14] = registers[11];
    context[15] = registers[12];
    context[16] = registers[13];
    context[17] = registers[14];
    context[18] = registers[15];
    context[19] = cpsr;
    context[20] = fault_address;
}

}  // namespace

void InitGuestSignals(GuestArena& arena) {
    g_arena = &arena;
    if (!arena.IsMapped(kFrameBase, kFrameSlots * kFrameSlotSize) &&
        !arena.Map(kFrameBase, kFrameSlots * kFrameSlotSize)) {
        TESSELLA_LOG_ERROR("Tessella",
                            "signals: cannot map the signal frame page");
        return;
    }

    struct sigaction action {};
    action.sa_handler = WakeupHandler;
    sigemptyset(&action.sa_mask);
    // No SA_RESTART: a guest thread parked in a syscall must wake up with EINTR
    // so it can reach the safe point that runs the handler.
    action.sa_flags = 0;
    if (::sigaction(kWakeupSignal, &action, nullptr) != 0) {
        TESSELLA_LOG_ERROR("Tessella",
                            "signals: cannot install the wakeup handler");
        return;
    }
    UnblockGuestSignalWakeup();
    g_ready.store(true, std::memory_order_release);
}

void UnblockGuestSignalWakeup() {
    sigset_t set;
    sigemptyset(&set);
    sigaddset(&set, kWakeupSignal);
    ::pthread_sigmask(SIG_UNBLOCK, &set, nullptr);
}

void SetGuestSignalAction(int signal, std::uint32_t handler, std::uint32_t flags,
                          std::uint32_t restorer, std::uint64_t mask) {
    if (signal <= 0 || signal >= 65) {
        return;
    }
    // A guest that installs a handler for a signal expects that signal to reach
    // its own code; one line per signal at boot names them, which is the
    // difference between "the runtime took the fault" and "nobody was there",
    // and it is the only way a stop-the-world signal becomes visible at all.
    if (handler != kSigDfl && handler != kSigIgn) {
        static std::atomic<std::uint64_t> reported{0};
        const std::uint64_t bit = 1ull << (signal - 1);
        if ((reported.fetch_or(bit, std::memory_order_relaxed) & bit) == 0) {
            if (signal == kSiSegv) {
                TESSELLA_LOG_INFO("Tessella", "signals: SIGSEGV handler at 0x%08x flags=0x%x",
                                handler, flags);
            } else {
                TESSELLA_LOG_INFO("Tessella", "signals: handler %d at 0x%08x flags=0x%x", signal,
                                handler, flags);
            }
        }
    }
    const std::lock_guard lock(g_actions_mutex);
    g_actions[signal].handler = handler;
    g_actions[signal].flags = flags;
    g_actions[signal].restorer = restorer;
    g_actions[signal].mask = mask;
}

bool HasGuestSignalHandler(int signal) {
    if (signal <= 0 || signal >= 65) {
        return false;
    }
    const std::lock_guard lock(g_actions_mutex);
    return g_actions[signal].handler != kSigDfl && g_actions[signal].handler != kSigIgn;
}

// Whether every signal in `deliverable` was installed with SA_RESTART, i.e.
// whether Linux would run the handler and then restart the wait instead of
// handing the guest an EINTR. A wait that answers EINTR to a restarted call
// invents a wakeup the guest never got on a device.
bool GuestSignalsRestart(std::uint64_t deliverable) {
    const std::lock_guard lock(g_actions_mutex);
    for (int signal = 1; signal < 65 && deliverable != 0; ++signal) {
        if ((deliverable & (1ull << (signal - 1))) == 0) {
            continue;
        }
        if ((g_actions[signal].flags & kSaRestart) == 0) {
            return false;
        }
    }
    return true;
}

bool SendGuestSignal(std::uint32_t tid, int signal) {
    if (signal <= 0 || signal >= 65) {
        return false;
    }
    // A guest thread running on a borrowed context carries the lender's
    // identity: bionic answers pthread_self() with the lender's pthread, and the
    // tid cached in it is what raise(), pthread_kill() and a collector's
    // stop-the-world address. The signal belongs to whoever runs on that
    // context, not to the lender parked in the container's stub.
    tid = BorrowingThreadForLender(tid);
    if (FindLiveGuestThread(tid) == nullptr) {
        return false;
    }
    RequestSignalForThread(tid, static_cast<int>(signal));
    // A thread blocked in a syscall has no instruction stream to interrupt: the
    // host signal makes that syscall fail with EINTR, and the guest's retry runs
    // through an SVC, which is the safe point where its handler is delivered.
    return ::syscall(__NR_tgkill, ::getpid(), static_cast<int>(tid), kWakeupSignal) == 0;
}

std::int32_t GuestSigaltstack(const std::uint32_t* new_stack, std::uint32_t* old_stack,
                              std::uint32_t current_sp) {
    AltStack& alt = t_alt_stack;
    const bool on_stack = OnAltStack(current_sp);
    if (old_stack != nullptr) {
        old_stack[0] = alt.sp;
        old_stack[1] = on_stack ? kSsOnstack : (alt.enabled ? 0 : kSsDisable);
        old_stack[2] = alt.size;
    }
    if (new_stack == nullptr) {
        return 0;
    }
    if (on_stack) {
        return -EPERM;
    }
    const std::uint32_t flags = new_stack[1] & ~kSsAutodisarm;
    if (flags == kSsDisable) {
        alt = AltStack{};
        return 0;
    }
    if (flags != 0 && flags != kSsOnstack) {
        return -EINVAL;
    }
    if (new_stack[2] < kMinSigstksz) {
        return -ENOMEM;
    }
    alt.sp = new_stack[0];
    alt.size = new_stack[2];
    alt.enabled = true;
    return 0;
}

void DeliverGuestSignals(A32Machine& machine) {
    if (!g_ready.load(std::memory_order_acquire) || g_arena == nullptr) {
        return;
    }
    for (;;) {
        const std::uint32_t signal = machine.TakePendingSignal();
        if (signal == 0) {
            return;
        }
        Action action;
        {
            const std::lock_guard lock(g_actions_mutex);
            action = g_actions[signal];
        }
        if (action.handler == kSigDfl || action.handler == kSigIgn) {
            // SIG_DFL termination is not emulated: the container never had
            // signal semantics, and killing the whole guest for a signal it
            // ignored would be a regression, not a feature.
            continue;
        }

        const std::uint32_t frame = AcquireFrame();
        if (frame == 0) {
            // Every frame is with a handler that is still running. Leaving the
            // signal pending offers it again at the next safe point.
            machine.RequestSignal(signal);
            return;
        }
        // siginfo_t on ARM32: int si_signo, si_errno, si_code, then the union.
        std::uint32_t info[32] = {};
        info[0] = signal;
        int code = 0;
        std::uint32_t value = 0;
        TakeGuestSignalInfo(static_cast<std::uint32_t>(::gettid()), static_cast<int>(signal),
                            &code, &value);
        info[2] = static_cast<std::uint32_t>(code);
        if (code == -2) {  // SI_TIMER
            info[5] = value;  // _timer: si_tid, si_overrun, si_sigval
        }
        std::memcpy(g_arena->Ptr(frame), info, sizeof(info));
        // The handler gets the context the thread was interrupted with. It used
        // to be zeroed: a handler that only read si_signo was fine, and a
        // collector's suspend handler -- which walks the stack the context names
        // -- was not.
        std::memset(g_arena->Ptr(frame + kUcontextOffset), 0, kUcontextSize);
        std::uint32_t registers[16] = {};
        for (std::uint32_t index = 0; index < 16; ++index) {
            registers[index] = machine.Reg(index);
        }
        WriteSigcontext(*g_arena, frame + kUcontextOffset, registers, machine.Cpsr(), 0);

        std::vector<std::uint32_t> arguments{signal};
        if ((action.flags & kSaSiginfo) != 0) {
            arguments.push_back(frame);
            arguments.push_back(frame + kUcontextOffset);
        }
        // A device runs a handler with the thread's own mask, the action's
        // sa_mask and (unless SA_NODEFER) the signal being handled all blocked,
        // and restores the previous mask when the handler returns. That is the
        // whole stop-the-world protocol: a suspend handler is installed with
        // sa_mask = everything, so the resume signal stays queued until the
        // handler itself drops into sigsuspend with a mask that lets it through.
        const std::uint64_t previous = machine.BlockedSignals();
        std::uint64_t during = previous | action.mask;
        if ((action.flags & kSaNodefer) == 0) {
            during |= 1ull << (signal - 1);
        }
        machine.SetBlockedSignals(during);
        machine.CallNestedPreservingRegisters(action.handler, arguments,
                                              HandlerStackTop(action.flags, registers[13]));
        if (machine.TakeNestedEscape()) {
            // The handler left through siglongjmp: see DeliverGuestFault.
            ReleaseFrame(frame);
            return;
        }
        machine.SetBlockedSignals(previous);
        ReleaseFrame(frame);
    }
}

namespace {
std::atomic<std::uint32_t> g_reporter_begin{0};
std::atomic<std::uint32_t> g_reporter_end{0};
}  // namespace

void SetGuestCrashReporterRange(std::uint32_t begin, std::uint32_t end) {
    g_reporter_begin.store(begin, std::memory_order_relaxed);
    g_reporter_end.store(end, std::memory_order_relaxed);
}

bool GuestTakesSignal(int signal) {
    if (signal <= 0 || signal >= 65) {
        return false;
    }
    std::uint32_t handler = 0;
    {
        const std::lock_guard lock(g_actions_mutex);
        handler = g_actions[signal].handler;
    }
    if (handler == kSigDfl || handler == kSigIgn) {
        return false;
    }
    const std::uint32_t begin = g_reporter_begin.load(std::memory_order_relaxed);
    const std::uint32_t end = g_reporter_end.load(std::memory_order_relaxed);
    return !(handler >= begin && handler < end);
}

namespace {
std::mutex g_info_mutex;
std::map<std::pair<std::uint32_t, int>, std::pair<int, std::uint32_t>> g_info;
}  // namespace

bool GuestThreadBlocks(std::uint32_t tid, int signal) {
    if (signal <= 0 || signal >= 65) {
        return false;
    }
    A32Machine* const machine = FindLiveGuestThread(BorrowingThreadForLender(tid));
    return machine != nullptr && (machine->BlockedSignals() & (1ull << (signal - 1))) != 0;
}

bool SendGuestSignalInfo(std::uint32_t tid, int signal, int code, std::uint32_t value) {
    {
        const std::lock_guard lock(g_info_mutex);
        g_info[{BorrowingThreadForLender(tid), signal}] = {code, value};
    }
    return SendGuestSignal(tid, signal);
}

void TakeGuestSignalInfo(std::uint32_t tid, int signal, int* code, std::uint32_t* value) {
    *code = static_cast<int>(kSiTkill);
    *value = 0;
    const std::lock_guard lock(g_info_mutex);
    const auto found = g_info.find({tid, signal});
    if (found != g_info.end()) {
        *code = found->second.first;
        *value = found->second.second;
        g_info.erase(found);
    }
}

namespace {

constexpr int kSigevSignal = 0;
constexpr int kSigevNone = 1;
constexpr int kSigevThreadId = 4;
constexpr int kSiTimer = -2;
constexpr int kTimerAbstime = 1;
constexpr int kSigalrm = 14;

using TimerClock = std::chrono::steady_clock;

struct GuestTimer {
    int clock = CLOCK_MONOTONIC;
    int notify = kSigevSignal;
    int signo = kSigalrm;
    std::uint32_t tid = 0;
    std::uint32_t value = 0;
    bool armed = false;
    TimerClock::time_point next{};
    std::chrono::nanoseconds interval{0};
};

std::mutex g_timer_mutex;
std::condition_variable g_timer_wake;
std::map<std::int32_t, GuestTimer> g_timers;
std::int32_t g_next_timer = 0;
bool g_timer_service = false;

struct Fire {
    std::uint32_t tid;
    int signo;
    std::uint32_t value;
};

void TimerService() {
    std::unique_lock lock(g_timer_mutex);
    for (;;) {
        const auto now = TimerClock::now();
        std::vector<Fire> fired;
        auto earliest = TimerClock::time_point::max();
        for (auto& [id, timer] : g_timers) {
            if (!timer.armed) {
                continue;
            }
            if (timer.next <= now) {
                if (timer.notify != kSigevNone) {
                    fired.push_back({timer.tid, timer.signo, timer.value});
                }
                if (timer.interval.count() > 0) {
                    // Expirations missed while nobody looked are one signal, as
                    // on Linux (the rest is the overrun count).
                    while (timer.next <= now) {
                        timer.next += timer.interval;
                    }
                } else {
                    timer.armed = false;
                }
            }
            if (timer.armed && timer.next < earliest) {
                earliest = timer.next;
            }
        }
        if (!fired.empty()) {
            lock.unlock();
            for (const Fire& fire : fired) {
                SendGuestSignalInfo(fire.tid, fire.signo, kSiTimer, fire.value);
            }
            lock.lock();
            continue;
        }
        if (earliest == TimerClock::time_point::max()) {
            g_timer_wake.wait(lock);
        } else {
            g_timer_wake.wait_until(lock, earliest);
        }
    }
}

std::chrono::nanoseconds SpecPart(const std::int32_t* part) {
    return std::chrono::seconds(part[0]) + std::chrono::nanoseconds(part[1]);
}

}  // namespace

std::int32_t GuestTimerCreate(int clock, bool has_event, std::uint32_t value, int signo,
                              int notify, std::uint32_t tid, std::uint32_t creator) {
    GuestTimer timer;
    timer.clock = clock;
    if (has_event) {
        if (notify != kSigevSignal && notify != kSigevNone && notify != kSigevThreadId) {
            return -EINVAL;
        }
        if (notify != kSigevNone && (signo <= 0 || signo >= 65)) {
            return -EINVAL;
        }
        timer.notify = notify;
        timer.signo = signo;
        timer.value = value;
        timer.tid = notify == kSigevThreadId ? tid : creator;
    } else {
        timer.tid = creator;
    }
    const std::lock_guard lock(g_timer_mutex);
    if (!g_timer_service) {
        g_timer_service = true;
        std::thread(TimerService).detach();
    }
    const std::int32_t id = g_next_timer++;
    if (!has_event) {
        timer.value = static_cast<std::uint32_t>(id);
    }
    g_timers[id] = timer;
    return id;
}

std::int32_t GuestTimerGet(std::int32_t id, std::int32_t spec[4]) {
    const std::lock_guard lock(g_timer_mutex);
    const auto found = g_timers.find(id);
    if (found == g_timers.end()) {
        return -EINVAL;
    }
    const GuestTimer& timer = found->second;
    std::chrono::nanoseconds left{0};
    if (timer.armed) {
        left = std::max(std::chrono::nanoseconds(0),
                        std::chrono::duration_cast<std::chrono::nanoseconds>(
                            timer.next - TimerClock::now()));
    }
    spec[0] = static_cast<std::int32_t>(timer.interval.count() / 1000000000);
    spec[1] = static_cast<std::int32_t>(timer.interval.count() % 1000000000);
    spec[2] = static_cast<std::int32_t>(left.count() / 1000000000);
    spec[3] = static_cast<std::int32_t>(left.count() % 1000000000);
    return 0;
}

std::int32_t GuestTimerSet(std::int32_t id, int flags, const std::int32_t spec[4],
                           std::int32_t old_spec[4], bool want_old) {
    if (want_old) {
        const std::int32_t got = GuestTimerGet(id, old_spec);
        if (got != 0) {
            return got;
        }
    }
    if (spec[1] < 0 || spec[1] >= 1000000000 || spec[3] < 0 || spec[3] >= 1000000000) {
        return -EINVAL;
    }
    const std::lock_guard lock(g_timer_mutex);
    const auto found = g_timers.find(id);
    if (found == g_timers.end()) {
        return -EINVAL;
    }
    GuestTimer& timer = found->second;
    timer.interval = SpecPart(spec);
    const std::chrono::nanoseconds value = SpecPart(spec + 2);
    if (value.count() == 0) {
        timer.armed = false;
    } else {
        std::chrono::nanoseconds relative = value;
        if ((flags & kTimerAbstime) != 0) {
            timespec now{};
            clock_gettime(timer.clock, &now);
            relative = value - (std::chrono::seconds(now.tv_sec) +
                                std::chrono::nanoseconds(now.tv_nsec));
            if (relative.count() < 0) {
                relative = std::chrono::nanoseconds(0);
            }
        }
        timer.next = TimerClock::now() + relative;
        timer.armed = true;
    }
    g_timer_wake.notify_all();
    return 0;
}

std::int32_t GuestTimerDelete(std::int32_t id) {
    const std::lock_guard lock(g_timer_mutex);
    if (g_timers.erase(id) == 0) {
        return -EINVAL;
    }
    g_timer_wake.notify_all();
    return 0;
}

bool DeliverGuestFault(A32Machine& machine, std::uint32_t address, int signal) {
    // Tessella (diagnóstico): um fault que o handler do próprio guest assume
    // nunca chega ao relatório da entrega falha, então um guest que morre
    // dentro do handler de crash não deixa pc nenhum. Loga o contexto
    // interrompido uma vez por site distinto, com teto global: um loop de
    // null-check fica quieto e um fault fatal ganha os registradores que
    // resolvem pc e endereço contra os símbolos da biblioteca.
    {
        static std::atomic<int> reported{0};
        static thread_local std::uint32_t last_pc = 0;
        static thread_local std::uint32_t last_address = 0;
        const std::uint32_t pc = machine.Reg(15);
        if (pc != last_pc || address != last_address) {
            last_pc = pc;
            last_address = address;
            if (reported.fetch_add(1, std::memory_order_relaxed) < 64) {
                const char* hle = machine.HleCallName();
                TESSELLA_LOG_ERROR(
                    "Tessella",
                    "fault delivered: sig=%d addr=%s pc=%s lr=%s sp=0x%08x fp=0x%08x "
                    "r0=%08x r1=%08x r2=%08x r3=%08x r4=%08x r5=%08x r6=%08x r7=%08x "
                    "r8=%08x hle=%s",
                    signal, tessella::DescribeGuestAddress(address).c_str(),
                    tessella::DescribeGuestAddress(pc).c_str(),
                    tessella::DescribeGuestAddress(machine.Reg(14)).c_str(),
                    machine.Reg(13), machine.Reg(11), machine.Reg(0), machine.Reg(1),
                    machine.Reg(2), machine.Reg(3), machine.Reg(4), machine.Reg(5),
                    machine.Reg(6), machine.Reg(7), machine.Reg(8),
                    hle != nullptr ? hle : "-");
            }
        }
    }
    // A guest access the arena could not serve: how long the guest's own handler
    // runs on it is part of the timeline, not an invisible detour.
    TESSELLA_ZONE("guest.fault");
    // One fault at a time on this thread: a handler that faults again is a guest
    // that cannot recover, and running a second handler on top of the first one
    // would only bury the first fault.
    // Tessella: the stack pointers the running deliveries interrupted. A fault
    // below the innermost one is inside its handler; one above it means that
    // handler left through siglongjmp and the guest is running its own code
    // again, so the fault is a new one (OpenSSL probes one instruction after
    // another, each under its own sigsetjmp).
    static thread_local std::vector<std::uint32_t> active;
    // Linux retries a fault whose handler returned to the faulting instruction,
    // forever and without a count: a runtime that turns faults into exceptions
    // does it by design, and a null check inside a loop is ordinary code, not a
    // broken run. The limit is only a watchdog against a guest that would spin
    // without ever reporting anything, so it sits far above any loop real code
    // makes; a change of call site means the guest moved on and starts over.
    static constexpr int kRetryLimit = 4096;
    static thread_local std::uint32_t retry_pc = 0;
    static thread_local std::uint32_t retry_lr = 0;
    static thread_local int retries = 0;

    if (!g_ready.load(std::memory_order_acquire) || g_arena == nullptr) {
        return false;
    }
    if (!active.empty() && machine.Reg(13) < active.back()) {
        return false;
    }
    const std::uint32_t signo = static_cast<std::uint32_t>(signal);
    Action action;
    {
        const std::lock_guard lock(g_actions_mutex);
        action = g_actions[signo];
    }
    if (action.handler == kSigDfl || action.handler == kSigIgn) {
        return false;
    }

    const std::uint32_t frame = AcquireFrame();
    if (frame == 0) {
        return false;
    }
    const std::uint32_t ucontext = frame + kUcontextOffset;
    std::memset(g_arena->Ptr(frame), 0, kFrameSlotSize);
    // A marker outside everything the guest reads. If it is gone when the
    // handler returns, a frame that was not ours overwrote this delivery.
    const std::uint32_t guard = 0x5a5a0000u | ((frame - kFrameBase) / kFrameSlotSize);
    const std::uint32_t guard_address = frame + kFrameSlotSize - 4;
    std::memcpy(g_arena->Ptr(guard_address), &guard, sizeof(guard));

    // siginfo_t, ARM32: si_signo, si_errno, si_code, then _sigfault.si_addr.
    // A page that exists but refuses the access is SEGV_ACCERR on a device, and
    // a handler that distinguishes the two reads si_code for it.
    std::uint32_t* const info = reinterpret_cast<std::uint32_t*>(g_arena->Ptr(frame));
    info[0] = signo;
    // SIGILL: ILL_ILLOPC with si_addr on the instruction.
    info[2] = signo == kSiSegv ? (g_arena->IsMapped(address, 1) ? kSegvAccerr : kSegvMaperr) : 1u;
    info[3] = address;

    std::uint32_t* const context =
        reinterpret_cast<std::uint32_t*>(g_arena->Ptr(ucontext + kUcMcontext));
    std::uint32_t interrupted[16] = {};
    for (std::uint32_t index = 0; index < 16; ++index) {
        interrupted[index] = machine.Reg(index);
    }
    const std::uint32_t interrupted_cpsr = machine.Cpsr();
    WriteSigcontext(*g_arena, ucontext, interrupted, interrupted_cpsr, address);

    std::vector<std::uint32_t> arguments{signo};
    if ((action.flags & kSaSiginfo) != 0) {
        arguments.push_back(frame);
        arguments.push_back(ucontext);
    }

    // A fault is delivered like any other signal: the thread's own mask and the
    // action's sa_mask apply, and SIGSEGV is blocked inside its own handler
    // unless SA_NODEFER asked otherwise. A runtime that nests fault handlers
    // reads the mask to decide whether it may fault again on this thread.
    const std::uint64_t previous = machine.BlockedSignals();
    std::uint64_t during = previous | action.mask;
    if ((action.flags & kSaNodefer) == 0) {
        during |= 1ull << (signo - 1);
    }
    machine.SetBlockedSignals(during);
    active.push_back(interrupted[13]);
    machine.CallNestedPreservingRegisters(action.handler, arguments,
                                          HandlerStackTop(action.flags, interrupted[13]));
    active.pop_back();
    if (machine.TakeNestedEscape()) {
        // siglongjmp put the mask it saved back itself, and the code it
        // returned to has already finished; the register file says where.
        ReleaseFrame(frame);
        return true;
    }
    machine.SetBlockedSignals(previous);

    // The handler ran with the interrupted file saved and restored around it, so
    // the only way to say "continue elsewhere" is the context it was given.
    // One line for the first fault a thread takes: a runtime that converts
    // faults into exceptions does it often, and each one is normal there.
    static thread_local bool logged = false;
    if (!logged) {
        logged = true;
        TESSELLA_LOG_INFO("Tessella",
                        "fault: signal %u at 0x%08x (%s) taken by the guest, pc=%s lr=%s "
                        "r0=0x%08x r1=0x%08x r2=0x%08x r3=0x%08x sp=0x%08x",
                        signo, address, tessella::DescribeGuestAddress(address).c_str(),
                        tessella::DescribeGuestAddress(interrupted[15]).c_str(),
                        tessella::DescribeGuestAddress(interrupted[14]).c_str(), interrupted[0],
                        interrupted[1], interrupted[2], interrupted[3], interrupted[13]);
    }
    std::uint32_t guard_after = 0;
    std::memcpy(&guard_after, g_arena->Ptr(guard_address), sizeof(guard_after));
    if (guard_after != guard) {
        TESSELLA_LOG_WARN("Tessella",
                        "signal: frame 0x%08x overwritten while the handler ran", frame);
    }

    // The retry count is checked before the context is applied: when the guest
    // really is stuck, the report has to name the instruction that faulted, not
    // the pc the handler wanted to resume at.
    if (retry_pc == interrupted[15] && retry_lr == interrupted[14]) {
        if (++retries > kRetryLimit) {
            TESSELLA_LOG_ERROR("Tessella",
                             "fault: 0x%08x faulted %d times from 0x%08x and every handler "
                             "returned to it; stopping the run",
                             retry_pc, retries, retry_lr);
            ReleaseFrame(frame);
            return false;
        }
    } else {
        retry_pc = interrupted[15];
        retry_lr = interrupted[14];
        retries = 0;
    }

    // A device restores the whole context on rt_sigreturn and resumes at the
    // saved pc, so a handler that repairs r0 (or any register) without moving pc
    // is honoured too. Comparing only pc and cpsr threw such a repair away and
    // retried the instruction with the old values.
    const std::uint32_t resume_pc = context[18];
    std::uint32_t pc = resume_pc;
    std::uint32_t cpsr = context[19];
    if ((pc & 1u) != 0) {
        // An exception handler is often a Thumb pointer with the bit still in it.
        pc &= ~1u;
        cpsr |= kThumbCpsr;
    }
    for (std::uint32_t index = 0; index <= 10; ++index) {
        machine.SetReg(index, context[3 + index]);
    }
    machine.SetReg(11, context[14]);
    machine.SetReg(12, context[15]);
    machine.SetReg(13, context[16]);
    machine.SetReg(14, context[17]);
    machine.SetReg(15, pc);
    machine.SetCpsr(cpsr);
    ReleaseFrame(frame);

    return true;
}

}  // namespace tessella
