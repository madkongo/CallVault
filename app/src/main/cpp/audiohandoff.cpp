// Native half of "Resilient recording" (audio-capture handoff).
//
// The privileged shell-uid daemon creates an AudioRecord, and this code extracts its IAudioRecord
// binder + control-block (cblk) ashmem fd so they can be handed to the always-alive app. The app then
// drains the cblk ring itself, which is why a recording survives the daemon being killed mid-call.
//
// Everything here is deliberately libc/NDK-only: the app process runs under a restricted linker
// namespace that cannot load libaudioclient at all, so the few framework symbols we need
// (javaObjectForIBinder) are resolved manually out of already-mapped libs instead of via dlsym.

#include <jni.h>
#include "handoff_ring.h"
#include <android/log.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <fcntl.h>
#include <dirent.h>
#include <elf.h>
#include <cstring>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <csetjmp>
#include <csignal>
#include <cerrno>
#include <vector>
#include <mutex>
#include "segment_flush.h"

#define TAG "CV:AudioHandoff"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

// ---- Manual symbol resolution: reach a function in an already-loaded lib that our ISOLATED app
// classloader namespace can't dlsym (the daemon's .so can't dlopen libandroid_runtime/libbinder, but
// those libs ARE mapped in the process). We compute the runtime address = load_bias + st_value, where
// load_bias comes from /proc/self/maps and st_value from the on-disk ELF .dynsym. Bypasses nativeloader.

// Load bias of a mapped lib = lowest mapping start for that path MINUS the min PT_LOAD p_vaddr.
static uintptr_t manualLibBase(const char *nameSuffix) {
    FILE *f = fopen("/proc/self/maps", "r");
    if (!f) return 0;
    char line[512];
    uintptr_t base = 0;
    size_t sl = strlen(nameSuffix);
    while (fgets(line, sizeof(line), f)) {
        char *path = strchr(line, '/');
        if (!path) continue;
        size_t pl = strlen(path);
        if (pl && path[pl - 1] == '\n') { path[--pl] = 0; }
        if (pl >= sl && strcmp(path + pl - sl, nameSuffix) == 0) {
            uintptr_t start = strtoull(line, nullptr, 16);
            if (base == 0 || start < base) base = start;   // lowest mapping = load address of hdr
        }
    }
    fclose(f);
    return base;
}

// Symbol's link-time st_value from the ELF file's .dynsym, plus the min PT_LOAD vaddr (for load_bias).
static uintptr_t manualSymOffset(const char *fullPath, const char *symbol, uintptr_t *minVaddrOut) {
    int fd = open(fullPath, O_RDONLY);
    if (fd < 0) return 0;
    struct stat st{};
    if (fstat(fd, &st) != 0) { close(fd); return 0; }
    void *m = mmap(nullptr, st.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (m == MAP_FAILED) return 0;
    auto *b = static_cast<uint8_t *>(m);
    auto *eh = reinterpret_cast<Elf64_Ehdr *>(b);
    uintptr_t off = 0, minVaddr = UINTPTR_MAX;
    auto *ph = reinterpret_cast<Elf64_Phdr *>(b + eh->e_phoff);
    for (int i = 0; i < eh->e_phnum; i++)
        if (ph[i].p_type == PT_LOAD && ph[i].p_vaddr < minVaddr) minVaddr = ph[i].p_vaddr;
    auto *sh = reinterpret_cast<Elf64_Shdr *>(b + eh->e_shoff);
    for (int i = 0; i < eh->e_shnum; i++) {
        if (sh[i].sh_type == SHT_DYNSYM) {
            auto *syms = reinterpret_cast<Elf64_Sym *>(b + sh[i].sh_offset);
            size_t n = sh[i].sh_size / sizeof(Elf64_Sym);
            const char *strtab = reinterpret_cast<const char *>(b + sh[sh[i].sh_link].sh_offset);
            for (size_t k = 0; k < n; k++) {
                if (strcmp(strtab + syms[k].st_name, symbol) == 0) { off = syms[k].st_value; break; }
            }
        }
    }
    munmap(m, st.st_size);
    if (minVaddrOut) *minVaddrOut = (minVaddr == UINTPTR_MAX) ? 0 : minVaddr;
    return off;
}

// Runtime address of `symbol` in an already-loaded lib. `suffix` matches /proc/self/maps; `fullPath`
// is the on-disk ELF (e.g. /system/lib64/libandroid_runtime.so).
static void *manualResolve(const char *suffix, const char *fullPath, const char *symbol) {
    uintptr_t base = manualLibBase(suffix);
    uintptr_t minVaddr = 0;
    uintptr_t off = manualSymOffset(fullPath, symbol, &minVaddr);
    if (!base || !off) { LOGI("manualResolve: %s base=%p off=%p FAIL", symbol, (void*)base, (void*)off); return nullptr; }
    void *addr = reinterpret_cast<void *>(base + off - minVaddr);
    LOGI("manualResolve: %s base=0x%lx off=0x%lx minVaddr=0x%lx -> %p",
         symbol, (unsigned long)base, (unsigned long)off, (unsigned long)minVaddr, addr);
    return addr;
}

// Guarded pointer reads (scanning object memory for candidate pointers can't crash).
//
// BabApps #432 (N2-055): the jump buffer and the "probing now" flag are per thread, and the handlers are swapped under one
// lock. A fault on a thread that is NOT probing is not ours: the previous handlers are put back and the handler returns, so
// the faulting instruction runs again under them (the normal crash, with its normal report), instead of jumping onto this
// thread's stack.
static thread_local sigjmp_buf g_hf;
static thread_local volatile bool g_inProbe = false;
static std::mutex g_probeLock;
static struct sigaction g_oldSegv{}, g_oldBus{};
static void hfHandler(int sig) {
    if (g_inProbe) siglongjmp(g_hf, 1);
    sigaction(sig, sig == SIGSEGV ? &g_oldSegv : &g_oldBus, nullptr);
}
static bool hfPlaus(void *p) { uintptr_t v = (uintptr_t) p; return (v & 7) == 0 && (v & 0x00FFFFFFFFFFFFFFull) >= 0x10000; }
static bool hfRead(void *a, void **o) {
    if (!hfPlaus(a)) return false;
    if (sigsetjmp(g_hf, 1)) { g_inProbe = false; return false; }
    g_inProbe = true;
    *o = *reinterpret_cast<void **>(a);
    g_inProbe = false;
    return true;
}
// Installs the guard handlers for one probe and puts the previous ones back on every exit (RAII), under one lock.
struct ProbeGuard {
    std::lock_guard<std::mutex> lock{g_probeLock};
    ProbeGuard() {
        struct sigaction sa{}; sa.sa_handler = hfHandler; sigemptyset(&sa.sa_mask);
        sigaction(SIGSEGV, &sa, &g_oldSegv); sigaction(SIGBUS, &sa, &g_oldBus);
    }
    ~ProbeGuard() { sigaction(SIGSEGV, &g_oldSegv, nullptr); sigaction(SIGBUS, &g_oldBus, nullptr); }
};

// True when [addr] lies inside a mapping of a library whose path ends in [suffix]; with [exec], only an r-x mapping counts.
static bool inLibMapping(uintptr_t addr, const char *suffix, bool exec) {
    FILE *f = fopen("/proc/self/maps", "r");
    if (!f) return false;
    char line[512];
    size_t sl = strlen(suffix);
    bool found = false;
    while (!found && fgets(line, sizeof(line), f)) {
        uintptr_t start = 0, end = 0; char perms[5] = {0};
        if (sscanf(line, "%lx-%lx %4s", (unsigned long *) &start, (unsigned long *) &end, perms) != 3) continue;
        if (addr < start || addr >= end) continue;
        char *path = strchr(line, '/');
        if (!path) break;
        size_t pl = strlen(path);
        if (pl && path[pl - 1] == '\n') path[--pl] = 0;
        if (pl < sl || strcmp(path + pl - sl, suffix) != 0) break;
        found = !exec || (perms[0] == 'r' && perms[2] == 'x');
        break;
    }
    fclose(f);
    return found;
}

// N2-055: a candidate BpBinder is wrapped (which calls into it) only when its vtable pointer lies in libbinder.so (vtables
// live in its read-only data, so any libbinder mapping) AND the vtable's first slot points into libbinder's code (r-x). A
// plausible pointer to something else, on a vendor build where AudioRecord is laid out differently, is refused here.
static bool vtableInLibbinder(void *bp) {
    void *vptr = nullptr, *slot0 = nullptr;
    {
        ProbeGuard g;
        if (!hfRead(bp, &vptr) || !hfPlaus(vptr) || !hfRead(vptr, &slot0)) return false;
    }
    return inLibMapping(reinterpret_cast<uintptr_t>(vptr), "libbinder.so", false) &&
           inLibMapping(reinterpret_cast<uintptr_t>(slot0), "libbinder.so", true);
}

// javaObjectForIBinder(JNIEnv*, const sp<IBinder>&) -> jobject (Java BinderProxy), manually resolved.
typedef jobject (*JavaObjForIBinderFn)(JNIEnv *, const void *);
static JavaObjForIBinderFn g_javaObjForIBinder = nullptr;

// Validate that `ptr` is a native android::AudioRecord: ptr+0x190 -> BpAudioRecord, +0x10 -> a BpBinder
// (plausible object with a plausible vptr). Used to pick the right long field from the Java AudioRecord.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_baba_callvault_services_recording_handoff_AudioHandoffNative_nativeValidateArPtr(JNIEnv *, jclass, jlong ptr) {
    ProbeGuard g;
    void *ar = reinterpret_cast<void *>(ptr), *bpAR = nullptr, *bp = nullptr, *vptr = nullptr;
    bool ok = hfRead(reinterpret_cast<uint8_t *>(ar) + 0x190, &bpAR) && hfPlaus(bpAR) &&
              hfRead(reinterpret_cast<uint8_t *>(bpAR) + 0x10, &bp) && hfPlaus(bp) &&
              hfRead(bp, &vptr) && hfPlaus(vptr);
    return ok ? JNI_TRUE : JNI_FALSE;
}

// Extract the IAudioRecord BpBinder (ptr+0x190 -> +0x10) and wrap it into a Java IBinder via the
// manually-resolved javaObjectForIBinder (bypassing the isolated-namespace dlsym block). Returns the
// Java IBinder (BinderProxy) the daemon can hand to the app via BinderDelivery, or null.
extern "C" JNIEXPORT jobject JNICALL
Java_com_baba_callvault_services_recording_handoff_AudioHandoffNative_nativeExtractBinder(JNIEnv *env, jclass, jlong ptr) {
    if (!g_javaObjForIBinder) {
        g_javaObjForIBinder = (JavaObjForIBinderFn) manualResolve(
            "libandroid_runtime.so", "/system/lib64/libandroid_runtime.so",
            "_ZN7android20javaObjectForIBinderEP7_JNIEnvRKNS_2spINS_7IBinderEEE");
    }
    if (!g_javaObjForIBinder) { LOGI("extractBinder: javaObjectForIBinder unresolved"); return nullptr; }

    void *ar = reinterpret_cast<void *>(ptr), *bpAR = nullptr, *bp = nullptr;
    bool ok;
    {
        ProbeGuard g;
        ok = hfRead(reinterpret_cast<uint8_t *>(ar) + 0x190, &bpAR) && hfPlaus(bpAR) &&
             hfRead(reinterpret_cast<uint8_t *>(bpAR) + 0x10, &bp) && hfPlaus(bp);
    }
    if (!ok) { LOGI("extractBinder: couldn't read BpBinder at ar+0x190/+0x10"); return nullptr; }
    if (!vtableInLibbinder(bp)) { LOGI("extractBinder: candidate %p is not a libbinder object; handoff refused", bp); return nullptr; }

    const void *spRef = bp;   // sp<IBinder> = { IBinder* }
    jobject jb = g_javaObjForIBinder(env, &spRef);
    LOGI("extractBinder: BpBinder=%p -> Java IBinder=%p", bp, jb);
    return jb;
}

// ioctl ASHMEM_GET_SIZE on an fd (the app uses this on the received cblk fd to mmap the RIGHT size,
// which varies with sample rate / frameCount — hardcoding 8192 broke at 48 kHz). -1 on failure.
extern "C" JNIEXPORT jint JNICALL
Java_com_baba_callvault_services_recording_handoff_AudioHandoffNative_nativeAshmemSize(JNIEnv *, jclass, jint fd) {
    return ioctl(fd, 0x00007704 /*ASHMEM_GET_SIZE*/, 0);
}

// Find the cblk ashmem fd in this process and return a DUP of it (caller owns the dup; the original stays
// owned by the AudioRecord). Identifies the cblk by its frameCount header field (word 42 = byte 168 =
// AudioRecord.bufferSizeInFrames) rather than a hardcoded byte size — the ashmem size varies with the
// sample rate, so size matching broke at 48 kHz. -1 if not found.
extern "C" JNIEXPORT jint JNICALL
Java_com_baba_callvault_services_recording_handoff_AudioHandoffNative_nativeFindCblkFd(JNIEnv *, jclass, jint expectedFrameCount) {
    DIR *d = opendir("/proc/self/fd");
    if (!d) return -1;
    struct dirent *e;
    char p[64], t[256];
    int result = -1;
    int skippedInvalid = 0;
    const uint32_t fc = static_cast<uint32_t>(expectedFrameCount);
    while ((e = readdir(d)) != nullptr) {
        if (e->d_name[0] == '.') continue;
        snprintf(p, sizeof(p), "/proc/self/fd/%s", e->d_name);
        ssize_t n = readlink(p, t, sizeof(t) - 1);
        if (n <= 0) continue;
        t[n] = 0;
        if (!strstr(t, "ashmem")) continue;
        int fd = atoi(e->d_name);
        int sz = ioctl(fd, 0x00007704 /*ASHMEM_GET_SIZE*/, 0);
        if (sz < 200) continue;                                   // too small to hold a cblk header
        void *m = mmap(nullptr, sz, PROT_READ, MAP_SHARED, fd, 0);
        if (m == MAP_FAILED) continue;
        uint32_t w42 = static_cast<volatile uint32_t *>(m)[42];   // frameCount field
        int32_t flags = static_cast<volatile int32_t *>(m)[44];   // audio_track_cblk_t::mFlags
        munmap(m, sz);
        if (w42 != fc) continue;
        // A block AudioFlinger has already invalidated belongs to a track that is gone — a previous call's,
        // still mapped because some fd kept it alive. Handing it over fails the new capture on its first
        // read with CBLK_INVALID and 0 bytes (every second call on a Redmi Note 10 Pro, 2026-09-27).
        if (flags & 0x04 /* CBLK_INVALID */) { skippedInvalid++; LOGI("nativeFindCblkFd: fd=%d is an invalidated block; skipped", fd); continue; }
        result = dup(fd); LOGI("nativeFindCblkFd: fd=%d sz=%d w42=%u -> dup=%d (skipped %d invalidated)", fd, sz, w42, result, skippedInvalid); break;
    }
    closedir(d);
    if (result < 0) LOGI("nativeFindCblkFd: no ashmem with frameCount=%u found", fc);
    return result;
}


// Phase-3 productionization: drain the surviving cblk ring and stream ORDERED interleaved PCM-16 to a
// pipe write-fd until STOPPED, keeping the track alive (w46=w47) exactly like nativeMonitorCblk. The app
// reads the pipe and encodes (MediaCodec + MediaMuxer) to the output file — the encode runs ENTIRELY in
// the app process, so it survives the daemon dying. `writeFd` ownership is transferred here: we close it
// on exit so the reader sees EOF and finalises the container. Ring geometry: frames of `frameSize` bytes
// (=2 mono, 4 stereo) start at byte `dataOff`; `frameCount` frames wrap the ring. `guardFrames` leaves
// the freshest N frames UNREAD each cycle (they may still be mid-write by the server) — killing torn-read
// glitches at the write cursor; we only advance mFront (w46) to what we actually consumed so the server
// won't overwrite guarded, not-yet-read frames.
//
// Stop control: `stopFlag` is a direct ByteBuffer whose first int the app flips to non-zero on call-end;
// we check it each cycle and exit cleanly. `maxSeconds` is a safety cap (max call length) so a lost stop
// signal can't drain forever. Replaces Phase-2's fixed duration — the app now owns the recording length.
// Why the drain ended. Returned to Kotlin so it reaches the app's OWN log file, which survives; the
// LOGI lines below go only to logcat, whose 256 KiB ring rotates within minutes of the event and is
// therefore empty by the time a user exports a report. Five field reports in a row failed to capture
// the reason for exactly that reason. Keep these values in sync with AudioHandoffNative.DrainExit.
#define DRAIN_EXIT_STOPPED      0   // stop flag flipped — the normal end of a recording
#define DRAIN_EXIT_INVALIDATED  1   // AudioFlinger tore the track down (CBLK_INVALID)
#define DRAIN_EXIT_STALLED      2   // server stopped advancing the ring
#define DRAIN_EXIT_MMAP_FAILED  3   // could not map the control block at all
#define DRAIN_EXIT_MAX_SECONDS  4   // ran to the safety cap without a stop signal
#define DRAIN_EXIT_PIPE_BROKEN  5   // the encoder went away; nothing is reading what we write
#define DRAIN_EXIT_STAGE_FULL   6   // the reader is alive but stopped reading: the stage hit its cap (BabApps #432, N2-031)
#define DRAIN_EXIT_SEGMENT_END  7   // the app asked to END THIS SEGMENT ONLY (G02-D3 K1): read no more, flush, leave the pipe open for the composite takeover
#define DRAIN_EXIT_SEGMENT_CLOSED 8 // a SEGMENT_END whose flush left half a frame in the pipe that could not be completed: the pipe was CLOSED here, nothing may be written into it (r5 K-H1)

// The final flush at a stop waits for the reader at most this long (BabApps #432, N2-030/#257): past it, or as soon as the
// app sets the abandon flag (the stop buffer's second int), the rest of the stage is given up and the pipe is closed here,
// by its one owner. The app never closes this descriptor while this function may still be writing to it.
#define FINAL_FLUSH_MAX_MS      3000
// A SEGMENT_END flush is shorter (G02-D3 design §4.3): the call goes on, so the app must not wait 3 s for a stalled reader. What is still staged at the bound is dropped
// and counted (statsOut[5]); the K1 gap is measured from the last frame READ (statsOut[6]), so the mark stays exact.
#define SEGMENT_FLUSH_MAX_MS    1000

extern "C" JNIEXPORT jint JNICALL
Java_com_baba_callvault_services_recording_handoff_AudioHandoffNative_nativeDrainToPipe(
        JNIEnv *env, jclass, jint fd, jint size, jint frameCount, jint dataOff, jint frameSize,
        jint guardFrames, jint writeFd, jobject stopFlag, jint maxSeconds, jboolean keepPipeOpen,
        jobject statsOut, jint stageCapBytes, jint trialOffset, jboolean preferred) {
    // statsOut: a direct ByteBuffer of int64s. The first four are
    // {bytesStreamed, droppedFrames, overrunEvents, elapsedMs}. Everything below is also LOGI'd, but
    // logcat is a 256 KiB ring that rotates within minutes and a user exports a report long after the
    // event, so anything only logged there is lost. These four numbers are what makes a short recording
    // explicable after the fact.
    // keepPipeOpen: the caller intends to resume into the SAME pipe with a fresh control block after
    // an abnormal exit, so the encoder must NOT see EOF. Closing here would finalise the container and
    // turn a recoverable mid-call track loss into the truncated file it used to be. On a clean stop
    // the pipe is still closed here, because that IS the end of the recording.
    void *base = mmap(nullptr, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (base == MAP_FAILED) { LOGI("drainToPipe: mmap FAILED"); if (!keepPipeOpen) close(writeFd); return DRAIN_EXIT_MMAP_FAILED; }
    int exitReason = DRAIN_EXIT_MAX_SECONDS;   // overwritten by whichever break fires below
    auto *stop = static_cast<volatile int32_t *>(env->GetDirectBufferAddress(stopFlag));
    // stop[1], when the buffer has room for it, is "abandon the final flush" (set by a stop whose encoder is late).
    volatile int32_t *abandonFlush = (stop != nullptr && env->GetDirectBufferCapacity(stopFlag) >= 8) ? stop + 1 : nullptr;
    // stop[2], when the buffer has room for it (12 bytes), is "end this segment only": no frames are read after it is seen, the stage is flushed within SEGMENT_FLUSH_MAX_MS
    // and the write fd is NEVER closed here (G02-D3 §4.3: the pipe belongs to the takeover that follows).
    volatile int32_t *segmentEnd = (stop != nullptr && env->GetDirectBufferCapacity(stopFlag) >= 12) ? stop + 2 : nullptr;
    int64_t lastReadBoottimeNs = 0;   // CLOCK_BOOTTIME of the last ring read that took frames: the K1 gap starts here
    // The stage never holds more than this (N2-031): a reader that is alive but stuck must not grow native memory for hours.
    const size_t stageCap = stageCapBytes > 0 ? static_cast<size_t>(stageCapBytes) : static_cast<size_t>(1) << 30;
    auto *w = reinterpret_cast<volatile uint32_t *>(base);
    auto *frontPtr = reinterpret_cast<volatile uint32_t *>(w + 46); // mFront
    auto *rearPtr = reinterpret_cast<volatile uint32_t *>(w + 47);  // mRear
    const uint32_t fc = static_cast<uint32_t>(frameCount);
    const uint32_t guard = static_cast<uint32_t>(guardFrames);
    const int fsz = frameSize;                // bytes per frame (2 mono, 4 stereo)
    // CRITICAL: the physical ring wraps at P2 = roundup(frameCount) to the next power of 2, and positions
    // are masked with (P2-1) — NOT modulo frameCount. This is what AudioRecordClientProxy::obtainBuffer
    // does (front &= mFrameCountP2-1). Wrapping at frameCount for non-power-of-2 sizes (all 48kHz configs)
    // read the wrong/zeroed region between frameCount and P2 => the gaps. (16kHz mono fc=2048 was already
    // a power of 2, which is why only it sounded clean.)
    uint32_t p2 = 1; while (p2 < fc) p2 <<= 1;
    const bool fits = trialOffset > dataOff && (fsz == 2 || fsz == 4) &&
        trialOffset % fsz == 0 && trialOffset + static_cast<int64_t>(p2) * fsz == size;
    WrapReader reader(static_cast<volatile uint8_t *>(base), dataOff, fits ? trialOffset : dataOff, preferred);

    // DECOUPLE ring consumption from downstream: the consumer MUST advance mFront on a steady cadence,
    // never blocking on the pipe. If it blocks (encoder/file backpressure), mFront stalls, the server laps
    // the ring (overrun), and we read corrupted/zeroed frames = periodic micro-gaps (the choppiness). So we
    // copy available frames into a heap stage + advance mFront IMMEDIATELY, then drain the stage to the
    // pipe NON-BLOCKING. A pipe stall only grows RAM, never stalls the ring read.
    fcntl(writeFd, F_SETFL, O_NONBLOCK);
    std::vector<uint8_t> stage; size_t drainOff = 0;
    // A write error that is NOT "try again" means the reader is gone for good — the encoder thread
    // died or was torn down. This used to be an unqualified `return`, which left the loop running: the
    // stage was never drained, never cleared, and grew at ~192 KB/s for the remaining maxSeconds. Four
    // hours of that is gigabytes of native heap and eventually a process abort, all while the app still
    // believed it was recording. Now it ends the drain and says why.
    bool pipeBroken = false;
    bool flushAbandoned = false;
    struct timespec flushStart{};
    int64_t flushMaxMs = FINAL_FLUSH_MAX_MS;
    auto flushMs = [&]() -> int64_t {
        struct timespec now{};
        clock_gettime(CLOCK_MONOTONIC, &now);
        return (now.tv_sec - flushStart.tv_sec) * 1000LL + (now.tv_nsec - flushStart.tv_nsec) / 1000000LL;
    };
    auto pumpPipe = [&](bool finalFlush) {
        if (finalFlush) clock_gettime(CLOCK_MONOTONIC, &flushStart);
        while (drainOff < stage.size()) {
            ssize_t n = write(writeFd, stage.data() + drainOff, stage.size() - drainOff);
            if (n > 0) { drainOff += static_cast<size_t>(n); }
            else if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
                if (!finalFlush) return;          // pipe full — keep it staged, retry next cycle
                // Final flush: wait for the reader, but bounded, and never past the app's abandon flag.
                if ((abandonFlush && __atomic_load_n(abandonFlush, __ATOMIC_ACQUIRE) != 0) || flushMs() >= flushMaxMs) {
                    LOGI("drainToPipe: final flush abandoned after %lldms with %zu bytes unwritten", (long long) flushMs(), stage.size() - drainOff);
                    flushAbandoned = true;
                    return;
                }
                usleep(2000); continue;
            } else {
                LOGI("drainToPipe: pipe write failed (errno=%d) — the reader is gone", errno);
                pipeBroken = true;
                return;
            }
        }
        stage.clear(); drainOff = 0;              // fully drained
    };

    uint32_t lastFront = *rearPtr;            // start from 'now' (server rear)
    long totalBytes = 0; int tick = 0; uint32_t prevRear = lastFront;
    const int CYCLE_US = 5000;                // 5 ms — keep ring occupancy tiny (<< the ring's ms)
    const int cyclesPerSec = 1000000 / CYCLE_US; // 200
    const long maxCycles = static_cast<long>(maxSeconds) * cyclesPerSec;

    // ---- Liveness of the handed-off track ------------------------------------------------------
    // We hold the cblk but NOT an AudioRecord object — that lives in the daemon, which by design may
    // be dead. AudioRecord::restoreRecord_l (the silent rebuild after an invalidation) is therefore
    // unreachable to us, and EVENT_NEW_IAUDIORECORD is never dispatched on the record path. So when
    // AudioFlinger invalidates the track we get NO exception, NO callback and NO dead binder — the
    // ring simply freezes and the recording truncates silently.
    //
    // Two independent detectors, both diagnostic: they end the drain cleanly (flush + EOF, so the
    // container still finalises) and say WHY in the log, instead of spinning to maxSeconds.
    auto *flagsPtr = reinterpret_cast<volatile int32_t *>(w + 44);  // audio_track_cblk_t::mFlags
    // Offsets cross-check against the empirically pinned geometry: mFlags(44), mState(45) sit
    // immediately before the union whose first member mFront is the verified word 46.
    const int32_t CBLK_INVALID_FLAG = 0x04;   // AudioTrackShared.h: "invalidated by AudioFlinger"
    // The server writes continuously while capturing — even a SILENCED track advances mRear at full
    // rate (silencing memsets the buffer, it does not stop the stream). So a rear that stops moving
    // means the stream itself is gone, not that the call went quiet. Generous, to never cut a healthy
    // recording short over a transient HAL hiccup.
    const int STALL_LIMIT_CYCLES = 10 * cyclesPerSec;
    uint32_t stallRear = lastFront;
    long stallSinceCycle = 0;
    // A real clock. Every "t~Ns" used to be i/cyclesPerSec, which assumes each iteration takes exactly
    // CYCLE_US — it does not, because the copy, the pipe write and scheduling all add to it. Those
    // timestamps understated elapsed time, and any reconciliation built on them would inherit the error.
    struct timespec tsStart{};
    clock_gettime(CLOCK_MONOTONIC, &tsStart);
    auto elapsedMs = [&]() -> int64_t {
        struct timespec now{};
        clock_gettime(CLOCK_MONOTONIC, &now);
        return (now.tv_sec - tsStart.tv_sec) * 1000LL + (now.tv_nsec - tsStart.tv_nsec) / 1000000LL;
    };
    int64_t droppedFrames = 0;   // audio thrown away on overrun — silent loss until now
    int overrunEvents = 0;
    LOGI("drainToPipe: start frameCount=%u P2=%u dataOff=%d frameSize=%d guard=%u maxSec=%d cycle=%dus (decoupled)", fc, p2, dataOff, fsz, guard, maxSeconds, CYCLE_US);
    for (long i = 0; i < maxCycles; i++) {
        if (pipeBroken) { exitReason = DRAIN_EXIT_PIPE_BROKEN; break; }
        if (stop && __atomic_load_n(stop, __ATOMIC_ACQUIRE) != 0) { LOGI("drainToPipe: stop requested at t=%lldms", (long long) elapsedMs()); exitReason = DRAIN_EXIT_STOPPED; break; }
        // A real stop wins over a segment end (checked first); a segment end reads nothing more and leaves the ring where it is.
        if (segmentEnd && __atomic_load_n(segmentEnd, __ATOMIC_ACQUIRE) != 0) { LOGI("drainToPipe: segment end requested at t=%lldms", (long long) elapsedMs()); exitReason = DRAIN_EXIT_SEGMENT_END; flushMaxMs = SEGMENT_FLUSH_MAX_MS; break; }
        uint32_t rear = __atomic_load_n(rearPtr, __ATOMIC_ACQUIRE);  // acquire: data reads see server's release

        // Definitive: AudioFlinger has torn the track down (input preempted at maxOpenCount, route
        // close, audioserver restart). Nothing in this process can rebuild it — stop and report.
        const int flags = __atomic_load_n(flagsPtr, __ATOMIC_RELAXED);
        reader.noteFlags(flags);
        if (flags & CBLK_INVALID_FLAG) {
            LOGI("drainToPipe: TRACK INVALIDATED by AudioFlinger (CBLK_INVALID) at t~%lds after %ld bytes "
                 "— recording ends here", i / cyclesPerSec, totalBytes);
            exitReason = DRAIN_EXIT_INVALIDATED;
            break;
        }
        // Belt-and-braces: the stream stopped without the flag being set for us to see.
        if (rear != stallRear) { stallRear = rear; stallSinceCycle = i; }
        else if (i - stallSinceCycle > STALL_LIMIT_CYCLES) {
            LOGI("drainToPipe: RING STALLED %ds at rear=%u after %ld bytes (capture stopped upstream) "
                 "— recording ends here", (int) ((i - stallSinceCycle) / cyclesPerSec), rear, totalBytes);
            exitReason = DRAIN_EXIT_STALLED;
            break;
        }
        uint32_t safeRear = (rear - lastFront > guard) ? rear - guard : lastFront; // hold back freshest
        uint32_t avail = safeRear - lastFront;     // unsigned wrap-safe frame count
        // Overrun: the drain fell more than a ring behind, so everything older than one ring is gone.
        // The encoder inserts no silence for it, so the timeline COMPRESSES — the file comes out short
        // rather than gappy, which looks exactly like truncation. Counted so it can be reported.
        if (avail > fc) { droppedFrames += (avail - fc); overrunEvents++; avail = fc; }
        if (avail > 0) {
            if (overrunEvents) reader.noteFlags(0x100);
            reader.append(stage, p2, lastFront, avail, fsz);
            totalBytes += static_cast<long>(avail) * fsz;
            struct timespec bt{}; clock_gettime(CLOCK_BOOTTIME, &bt);
            lastReadBoottimeNs = static_cast<int64_t>(bt.tv_sec) * 1000000000LL + bt.tv_nsec;
        }
        lastFront = safeRear;
        __atomic_store_n(frontPtr, safeRear, __ATOMIC_RELEASE); // advance mFront NOW (before any pipe I/O)
        pumpPipe(false);                          // best-effort non-blocking drain
        if (stage.size() - drainOff > stageCap) {
            LOGI("drainToPipe: STAGE FULL (%zu bytes waiting, the reader stopped reading) — recording ends here", stage.size() - drainOff);
            exitReason = DRAIN_EXIT_STAGE_FULL;
            break;
        }
        if (drainOff > (1u << 20)) trimWrittenFrames(stage, drainOff, static_cast<size_t>(fsz)); // whole frames only: drainOff may be mid-frame (r6 H1b)
        if ((i + 1) % cyclesPerSec == 0) {
            LOGI("drainToPipe t=%2ds rear=%u (+%u) bytes=%ld staged=%zu", tick, rear, rear - prevRear, totalBytes, stage.size() - drainOff);
            prevRear = rear; tick++;
        }
        usleep(CYCLE_US);
    }
    pumpPipe(true);                           // flush remaining stage (blocking-ish) before EOF
    // A SEGMENT_END keeps the pipe open for the composite takeover, so the stream it carries must end on a whole frame (r5, Kotlin review H1): an abandoned flush may have left half a frame in
    // it. The frame is finished with its real bytes (bounded); if that cannot be done the pipe is closed and the exit says so, so nothing is ever written after half a frame.
    bool fdClosedHere = false;
    if (exitReason == DRAIN_EXIT_SEGMENT_END && !completeFrame(writeFd, stage.data(), stage.size(), drainOff, static_cast<size_t>(fsz), SEGMENT_FLUSH_MAX_MS)) {
        LOGI("drainToPipe: segment end left half a frame in the pipe and could not complete it — the pipe is closed here (%zu bytes unwritten)", stage.size() - drainOff);
        close(writeFd);
        fdClosedHere = true;
        exitReason = DRAIN_EXIT_SEGMENT_CLOSED;
    }
    // Close only when this really is the end. A resumable exit leaves the pipe open so the next drain
    // writes into the same stream and the encoder never notices the seam.
    const bool resumable = (exitReason != DRAIN_EXIT_STOPPED);
    // A SEGMENT_END never closes the fd, whatever keepPipeOpen says: the recording goes on in the same pipe (the composite takeover writes into it).
    if (!fdClosedHere && exitReason != DRAIN_EXIT_SEGMENT_END && !(keepPipeOpen && resumable)) close(writeFd);   // EOF -> reader finalises the container
    munmap(base, size);
    LOGI("drainToPipe: done, %ld PCM bytes streamed (exit=%d, dropped=%lld frames in %d overruns, %lldms, flushAbandoned=%d)",
         totalBytes, exitReason, (long long) droppedFrames, overrunEvents, (long long) elapsedMs(), flushAbandoned ? 1 : 0);
    if (statsOut != nullptr) {
        auto *s = static_cast<int64_t *>(env->GetDirectBufferAddress(statsOut));
        if (s != nullptr && env->GetDirectBufferCapacity(statsOut) >= 32) {
            s[0] = (int64_t) totalBytes;
            s[1] = droppedFrames;
            s[2] = (int64_t) overrunEvents;
            s[3] = elapsedMs();
            // BabApps #432 round 2 (B1-3): the tail dropped by an abandoned final flush reaches Kotlin, not only logcat.
            if (env->GetDirectBufferCapacity(statsOut) >= 48) {
                s[4] = flushAbandoned ? 1 : 0;
                // Unwritten bytes whether the flush was abandoned or ended on a broken pipe (round 3, L3).
                s[5] = (int64_t) (stage.size() - drainOff);
            }
            // G02-D3: the BOOTTIME of the last frame read (0 when none was), for the K1 gap.
            if (env->GetDirectBufferCapacity(statsOut) >= 56) s[6] = lastReadBoottimeNs;
            if (env->GetDirectBufferCapacity(statsOut) >= 72) {
                s[7] = reader.initial.qualified;
                s[8] = reader.initial.bad;
            }
            if (env->GetDirectBufferCapacity(statsOut) >= 96) {
                s[9] = reader.candidate.qualified;
                s[10] = reader.candidate.bad;
                s[11] = reader.usingCandidate ? 1 : 0;
            }
        }
    }
    return exitReason;
}
