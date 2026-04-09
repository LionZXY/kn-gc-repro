@file:OptIn(
    NativeRuntimeApi::class,
    ExperimentalNativeApi::class,
    ExperimentalCoroutinesApi::class,
    DelicateCoroutinesApi::class
)

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.experimental.ExperimentalNativeApi
import kotlin.time.Duration.Companion.milliseconds
import platform.darwin.*

/**
 * Reproducer for K/N SIGSEGV in StringBuilder.append(String) during PMCS GC.
 *
 * Production crash (Kotlin 2.3.20, macOS ARM64, KMP framework in SwiftUI app):
 *
 *   Thread 20 (GCD):  _platform_memmove → insertString → StringBuilder.append
 *                      in string interpolation: info { "Receive $deviceName for $deviceId" }
 *   Thread 5:          PmcsGCTraits::PerformFullGC (actively sweeping)
 *   Thread 6:          MutatorAssists::safePoint() (K/N Worker paused for GC)
 *
 * The GC sweeps the String's backing CharArray while the GCD thread is still
 * copying it via memmove. The faulting address is in unmapped memory between
 * MALLOC metadata regions — classic use-after-free.
 *
 * The race requires the GC to miss a GCD thread's stack references during
 * the suspension phase. This is more likely when K/N runs as a framework
 * embedded in a Swift app (GCD thread pool shared with Swift runtime).
 *
 * See also: KT-83470 (race in TryRequestThreadsSuspension, reportedly fixed
 * in 2.3.20 — but this crash IS on 2.3.20).
 */

// --- Blackhole to prevent dead-code elimination ---

private var sink: Any? = null

// Not inline — compiler cannot eliminate the global write
private fun blackhole(value: Any?) {
    sink = value
}

// Simulates LogTagProvider.info { } from production code
private inline fun logInfo(tag: String, message: () -> String) {
    blackhole(message())
}

// --- GC configuration ---

private fun configureAggressiveGC() {
    GC.autotune = false
    GC.targetHeapBytes = 256L * 1024       // 256 KB — force frequent collections
    GC.minHeapBytes = 128L * 1024          // 128 KB
    GC.maxHeapBytes = 512L * 1024          // 512 KB
    GC.regularGCInterval = 5.milliseconds  // Timer-based GC every 5ms
}

// --- Main reproducer ---

/**
 * Run the reproducer for [durationSeconds].
 *
 * Approach 1: Coroutines (combine + flatMapLatest + StringBuilder.append)
 *             on Dispatchers.Default (GCD) — exact production pattern.
 *
 * Approach 2: Raw dispatch_async blocks to GCD — stresses K/N runtime
 *             thread registration/deregistration.
 *
 * Both run concurrently with aggressive GC pressure.
 */
fun runReproducer(durationSeconds: Int = 120) {
    println("=== K/N GC race condition reproducer ===")
    println("Kotlin: ${KotlinVersion.CURRENT}")

    configureAggressiveGC()
    println("GC: target=${GC.targetHeapBytes}B, min=${GC.minHeapBytes}B, " +
            "max=${GC.maxHeapBytes}B, interval=${GC.regularGCInterval}")

    val deviceNameFlow = MutableStateFlow("InitialDevice")
    val connectionIdFlow = MutableStateFlow("conn-initial")
    val workerDispatcher = newFixedThreadPoolContext(4, "KNWorker")

    runBlocking {
        // ================================================================
        // PRODUCERS: rapidly update StateFlows with varying-size strings
        // ================================================================

        // Fast producer on K/N Worker thread
        launch(workerDispatcher) {
            var i = 0L
            while (isActive) {
                // Varying lengths: 0..499 chars. Larger strings = wider memmove window.
                deviceNameFlow.value = "BUSYLib-${"N".repeat((i % 500).toInt())}-$i"
                i++
                if (i % 50 == 0L) yield()
            }
        }

        // ID producer on GCD
        launch(Dispatchers.Default) {
            var i = 0L
            while (isActive) {
                connectionIdFlow.value = "uid-${i % 10}-${"I".repeat((i % 200).toInt())}"
                i++
                delay(1)
            }
        }

        // ================================================================
        // CONSUMERS on Dispatchers.Default (GCD threads)
        // Exact crash pattern from BUSYLibNameWatcher.kt:61
        // ================================================================

        repeat(16) { id ->
            launch(Dispatchers.Default) {
                combine(deviceNameFlow, connectionIdFlow) { name, connId ->
                    flowOf(name to connId)
                }.flatMapLatest { it }
                    .collect { (deviceName, deviceId) ->
                        // This is the exact crash point:
                        // String interpolation → StringBuilder.append → memmove
                        logInfo("GCD-$id") { "Receive $deviceName for $deviceId" }
                    }
            }
        }

        // ================================================================
        // CONSUMERS on K/N Worker threads (mixed dispatcher environment)
        // ================================================================

        repeat(4) { id ->
            launch(workerDispatcher) {
                combine(deviceNameFlow, connectionIdFlow) { name, connId ->
                    flowOf(name to connId)
                }.flatMapLatest { it }
                    .collect { (deviceName, deviceId) ->
                        logInfo("Worker-$id") { "Receive $deviceName for $deviceId" }
                    }
            }
        }

        // ================================================================
        // CROSS-DISPATCHER context switches
        // Moves continuations between GCD and Worker threads,
        // stressing the GC's thread tracking.
        // ================================================================

        repeat(4) { id ->
            launch(Dispatchers.Default) {
                deviceNameFlow.collect { deviceName ->
                    // Capture on GCD, switch to Worker
                    withContext(workerDispatcher) {
                        blackhole("Cross-$id: $deviceName")
                    }
                    // Back on GCD, use the same string reference
                    blackhole("Back-$id: $deviceName")
                }
            }
        }

        // ================================================================
        // GC SCHEDULING from multiple dispatchers
        // ================================================================

        launch(Dispatchers.Default) {
            while (isActive) { GC.schedule(); yield() }
        }
        launch(workerDispatcher) {
            while (isActive) { GC.schedule(); yield() }
        }

        // ================================================================
        // ALLOCATION PRESSURE — similar-sized strings to encourage reuse
        // of freed CharArray memory, making use-after-free more visible.
        // ================================================================

        repeat(6) { id ->
            launch(if (id % 2 == 0) Dispatchers.Default else workerDispatcher) {
                while (isActive) {
                    buildList {
                        repeat(300) { j ->
                            add("alloc-$id-$j-${"G".repeat((j * 3) % 300)}")
                        }
                    }
                    yield()
                }
            }
        }

        // ================================================================
        // FLOW CHURN — rapidly create/cancel inner flows via flatMapLatest.
        // Each cancellation drops continuation references, making the old
        // String only reachable from the collecting thread's stack.
        // ================================================================

        repeat(8) { id ->
            launch(Dispatchers.Default) {
                while (isActive) {
                    withTimeoutOrNull(1) {
                        deviceNameFlow.map { name ->
                            buildString {
                                append("churn-$id-")
                                append(name)
                                append("-end")
                            }
                        }.collect { blackhole(it) }
                    }
                }
            }
        }

        // ================================================================
        // RAW GCD DISPATCH — bypasses coroutines, dispatches K/N blocks
        // directly to GCD via ObjC bridge. Stresses thread registration.
        // ================================================================

        val gcdQueue = dispatch_get_global_queue(0, 0u)
        launch(Dispatchers.Default) {
            while (isActive) {
                val name = deviceNameFlow.value
                val connId = connectionIdFlow.value
                dispatch_async(gcdQueue) {
                    // K/N code running on a raw GCD block (ObjC bridge path)
                    val msg = buildString {
                        append("RawGCD: ")
                        append(name)
                        append(" / ")
                        append(connId)
                    }
                    blackhole(msg)
                }
                yield()
            }
        }

        // ================================================================
        // RUN
        // ================================================================

        println()
        println("Running for ${durationSeconds}s with:")
        println("  - 16 GCD consumers (combine+flatMapLatest+StringBuilder)")
        println("  - 4 Worker consumers")
        println("  - 4 cross-dispatcher switchers")
        println("  - 8 flow churners")
        println("  - 6 allocation pressure generators")
        println("  - 2 GC schedulers")
        println("  - 1 raw GCD dispatcher")
        println()
        println("If this crashes with SIGSEGV in _platform_memmove, the bug is confirmed.")
        println("If no crash, try framework mode: ./run-with-swift.sh")
        println()

        delay(durationSeconds * 1000L)

        println("No crash after ${durationSeconds}s.")
        coroutineContext.cancelChildren()
        coroutineContext.job.children.forEach { it.join() }
        workerDispatcher.close()
    }
}
