/**
 * API exported to Swift via the KNGCRepro.framework.
 *
 * Swift usage:
 *   import KNGCRepro
 *   ExactReproducerKt.runReproducer(durationSeconds: 120)
 *
 * The framework is built with:
 *   ./gradlew linkDebugFrameworkNative
 *
 * Or use the convenience script:
 *   ./run-with-swift.sh
 */

// All public functions from ExactReproducer.kt are automatically exported
// in the framework's Obj-C/Swift header. No additional wrapper needed.
//
// Exported API:
//   ExactReproducerKt.runReproducer(durationSeconds:)  — blocking, runs for N seconds
//   ExactReproducerKt.configureAggressiveGC()          — (private, not exported)
