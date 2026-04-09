import Foundation
import KNGCRepro

print("=== Swift host for K/N GC race reproducer ===")
print("This mode matches production: K/N framework embedded in a Swift app.")
print("GCD thread pool is shared between Swift runtime and K/N runtime.")
print()

// ================================================================
// SWIFT-SIDE GCD PRESSURE
// Create heavy concurrent activity from Swift to share GCD thread pool
// with K/N. In production, SwiftUI layout runs on the main thread and
// dispatches work to GCD — we simulate that here.
// ================================================================

let concurrentQueue = DispatchQueue(label: "swift.thread.pressure", attributes: .concurrent)

// Swift string allocation/deallocation on GCD threads.
// This creates memory pressure and thread pool contention.
for i in 0..<8 {
    concurrentQueue.async {
        while true {
            autoreleasepool {
                var strings: [String] = []
                for j in 0..<500 {
                    strings.append("swift-\(i)-\(j)-" + String(repeating: "S", count: j % 300))
                }
                strings.removeAll()
            }
        }
    }
}

// Foundation object churn on GCD (simulates app activity)
for i in 0..<4 {
    concurrentQueue.async {
        while true {
            autoreleasepool {
                let dict = NSMutableDictionary()
                for j in 0..<200 {
                    dict["key-\(i)-\(j)"] = "value-\(String(repeating: "V", count: j % 200))"
                }
            }
        }
    }
}

// Rapid dispatch_async to flood the GCD thread pool
// (simulates SwiftUI dispatching layout work)
for _ in 0..<4 {
    DispatchQueue.global().async {
        while true {
            for _ in 0..<100 {
                DispatchQueue.global().async {
                    let _ = UUID().uuidString
                }
            }
            usleep(1000) // 1ms between bursts
        }
    }
}

print("Swift-side GCD pressure started: 8 string allocators, 4 Foundation churners, 4 dispatch flooders")

// ================================================================
// START K/N REPRODUCER
// Call into the K/N framework on a GCD thread, just like production.
// The K/N code will run coroutines on Dispatchers.Default (GCD),
// sharing the thread pool with Swift activity above.
// ================================================================

print("Starting K/N reproducer on GCD thread...")
print()

DispatchQueue.global(qos: .userInitiated).async {
    ExactReproducerKt.runReproducer(durationSeconds: 120)
    exit(0)
}

// ================================================================
// MAIN RUNLOOP
// Keep the main thread running with a RunLoop, exactly like a
// real macOS/iOS app. This is critical: the main thread's RunLoop
// participation affects GCD thread pool management.
// ================================================================

// Periodic main-thread work (simulates UI updates)
Timer.scheduledTimer(withTimeInterval: 0.016, repeats: true) { _ in  // ~60fps
    autoreleasepool {
        let _ = "main-thread-work-\(Date())"
    }
}

RunLoop.main.run(until: Date(timeIntervalSinceNow: 130))
print("Done. No crash after timeout.")
