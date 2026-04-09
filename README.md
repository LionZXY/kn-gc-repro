# SIGSEGV in StringBuilder.append during PMCS GC (Kotlin/Native 2.3.20)

`EXC_BAD_ACCESS (SIGSEGV)` / `KERN_INVALID_ADDRESS` in `_platform_memmove` called from `StringBuilder.append(String)` on Kotlin/Native 2.3.20, macOS ARM64.

The crash occurs in a production macOS SwiftUI app where a KMP framework is embedded. The PMCS GC sweeps a String's backing `CharArray` while a GCD thread is still copying it via `memmove`.

## Environment

| Component | Version |
|---|---|
| Kotlin | 2.3.20 |
| kotlinx-coroutines | 1.10.2 |
| Platform | macOS 15.7.4, ARM64 (Apple Silicon) |
| GC | PMCS (default) |
| App | SwiftUI macOS app with embedded KMP framework |

## Crash Summary

```
Exception Type:  EXC_BAD_ACCESS (SIGSEGV)
Exception Codes: KERN_INVALID_ADDRESS at 0x000000011fbf3fea

VM Region Info: 0x11fbf3fea is not in any region.
    MALLOC metadata  11fbec000-11fbf0000  [16K]
    ---> GAP OF 0x4000 BYTES
    Memory Tag 246   11fbf4000-11fc14000  [128K]
```

The faulting address is in unmapped memory between MALLOC metadata regions — use-after-free.

### Crashed Thread (Thread 20, GCD dispatch worker)

```
0   libsystem_platform.dylib  _platform_memmove + 544
1   BusyLibKMP                kotlin.text.insertString(CharArray, Int, String)  (StringBuilder.kt:948)
2   BusyLibKMP                kotlin.text.StringBuilder.append(String?)         (StringBuilder.kt:241)
3   BusyLibKMP                <inlined-lambda>                                  (BUSYLibNameWatcher.kt:61)
    // String interpolation: info { "Receive $deviceName for $deviceId" }
...
19  BusyLibKMP                DarwinGlobalQueueDispatcher$dispatch              (Dispatchers.kt:22)
22  libdispatch.dylib         _dispatch_call_block_and_release
```

### Concurrent GC Activity

```
Thread 5:
0   libsystem_kernel.dylib    swtch_pri                         // GC yielding CPU
2   BusyLibKMP                PmcsGCTraits::PerformFullGC       // GC actively sweeping

Thread 6:
3   BusyLibKMP                MutatorAssists::safePoint()       // K/N Worker paused for GC
4   BusyLibKMP                safePointActionImpl
```

Thread 5 (GC) is performing a full collection and yielding. Thread 6 (K/N Worker) properly reached a safepoint. But **Thread 20 (GCD) did NOT reach a safepoint** — it's still executing `memmove`, reading from memory that the GC has already swept.

## Source Code at Crash Point

```kotlin
// BUSYLibNameWatcher.kt
combine(
    orchestrator.getState(),
    featureProvider.get<FSettingsFeatureApi>()
) { state, featureApi -> ... }
    .flatMapLatest { it }
    .collect { (deviceName, deviceId) ->
        info { "Receive $deviceName for $deviceId" }  // <-- SIGSEGV here
        updateDeviceName(deviceId, deviceName)
    }
```

The string interpolation `"Receive $deviceName for $deviceId"` calls `StringBuilder.append(deviceName)`, which does `memmove` to copy the string's backing `CharArray`. The `CharArray` has been freed by the GC.

## Root Cause Analysis

The crashed thread (Thread 20) runs on a **GCD dispatch queue** (`DarwinGlobalQueueDispatcher` / `Dispatchers.Default`), **not** a K/N Worker thread. GCD threads register/deregister with the K/N runtime dynamically.

During PMCS GC full collection:

1. GC requests all mutator threads to reach a safepoint
2. K/N Worker threads (Thread 6) properly suspend
3. **GCD thread (Thread 20) is missed** — its stack references are not scanned
4. GC sweeps the `String`'s backing `CharArray` (only reachable from Thread 20's stack)
5. Thread 20 continues `memmove` → reads freed memory → SIGSEGV

This is the same class of bug as [KT-83470](https://youtrack.jetbrains.com/issue/KT-83470) (race condition in `TryRequestThreadsSuspension`), which was reportedly fixed in 2.3.20. However, **this crash IS on 2.3.20**, suggesting the fix is incomplete for the framework-in-Swift-app scenario where GCD thread pool is shared between Swift and K/N runtimes.

## How to Reproduce

### Mode 1: Standalone executable (less likely to crash)

```bash
./gradlew runDebugExecutableNative
```

Runs the exact code pattern with aggressive GC pressure for 120 seconds. May not crash because in standalone mode, K/N controls the entire process and GCD thread management is simpler.

### Mode 2: Framework + Swift host (matches production)

```bash
./run-with-swift.sh
```

Builds the K/N framework, compiles a Swift host app against it, and runs. The Swift host:
- Creates GCD thread pool pressure from Swift (string allocation, Foundation object churn, dispatch flooding)
- Runs a main RunLoop (like a real macOS app)
- Calls into the K/N framework on a GCD thread

This mode matches the production environment:
- K/N compiled as `.framework` embedded in a Swift process
- GCD thread pool shared between Swift runtime and K/N runtime
- Main thread runs NSRunLoop (not `runBlocking`)
- Concurrent Swift runtime activity on shared threads

### Both modes

The reproducer runs for 120 seconds with:
- 16 GCD consumer coroutines (combine + flatMapLatest + StringBuilder.append)
- 4 K/N Worker consumer coroutines
- 4 cross-dispatcher context switchers
- 8 flow churners (rapid create/cancel via flatMapLatest)
- 6 allocation pressure generators
- 2 GC schedulers (GC.schedule() in tight loops)
- 1 raw GCD dispatcher (dispatch_async blocks via ObjC bridge)
- GC tuned for maximum frequency: 256KB target heap, 5ms collection interval

## Related Issues

- [KT-83470](https://youtrack.jetbrains.com/issue/KT-83470): Race condition in `TryRequestThreadsSuspension` — reportedly fixed in 2.3.20, but crash persists
- [KT-71484](https://youtrack.jetbrains.com/issue/KT-71484): CMS GC crash in K/N on iOS
- [KT-76851](https://youtrack.jetbrains.com/issue/KT-76851): GC Scheduler MutatorAssists timing issue

## Files

| File | Description |
|---|---|
| `crashlog.crash` | Full production crash report (macOS `.crash` format) |
| `src/nativeMain/kotlin/ExactReproducer.kt` | Core reproducer logic |
| `src/nativeMain/kotlin/Main.kt` | Entry point for standalone mode |
| `swift-host/main.swift` | Swift host for framework mode |
| `run-with-swift.sh` | Build + run script for framework mode |
