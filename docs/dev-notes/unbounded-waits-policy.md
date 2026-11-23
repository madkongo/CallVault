# Unbounded waits policy

Status: written 2026-11-23 (BabApps #402, fixer-checklist item 3). 🧪 VERIFYING: the guard test passes; the owner has
not confirmed the policy.

## Rule

Every wait on another thread, a binder, a shell, WorkManager or the network has a deadline, and on timeout the work is
cancelled or its resource closed (a timed-out `Future.get` does not stop the work). No `CompletableFuture` on the common
pool for binder/shell calls: pass a dedicated, named executor.

## Guard test

`UnboundedWaitGuardTest` scans Kotlin under `app/src/main/java` (comments stripped) and counts per file:
1. `FUTURE_GET`: `.get()` with no arguments on a Future-like receiver: directly after `getWorkInfos*`, `enqueue*`,
   `submit`, `supplyAsync`, `runAsync` or a name containing `Future(s)`, or on a `val`/`var` declared as a Future or
   initialised from one of those. Atomics, maps, prefs and `.get(timeout, unit)` are not matched.
2. `THREAD_JOIN`: `.join()` with no arguments on a name declared as `Thread`/`thread {}` or ending in `Thread`.
3. `LATCH_AWAIT`: `.await()` with no arguments on a `CountDownLatch` (declared, or a name containing `latch`).
4. `COMMON_POOL`: `supplyAsync` / `runAsync` with no executor (second) argument, including the lambda-only form.

Coroutine `Deferred.await()` and `Job.join()` are not matched: they are cancellable and bounded with `withTimeout*`.
A file may not exceed its baseline and a file not listed may have none; a baseline above the real count fails
(ratchet). The failure names the line, the rule and the fix. An unusual receiver name the heuristic cannot see is a
known blind spot; name futures/threads/latches plainly.

## Baseline (2026-11-23)

| File | Count | Reason |
|---|---|---|
| `server/SingleFlight.kt` | 1 | `joined.get()` when `joinTimeoutMs == null`: a joiner waits for the run it joined. No caller passes a deadline yet; `RecorderBackend` is to choose one (C133). Remove the null branch then and lower this to 0. |
