// The one on-device transcription run, shared by the two engines in this library (whispercv.cpp, tinyasrcv.cpp).
// TranscriptionEngine serialises every run, so there is only ever one to stop or to report on. Defined in whispercv.cpp.
#pragma once
#include <atomic>

/** Set from any thread to abort the run in progress; cleared only by Kotlin at a handover (N2-118). */
extern std::atomic<bool> g_abort;

/** How far through the current pass the engine is, 0-100. */
extern std::atomic<int> g_progress;
