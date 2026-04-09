plugins {
    kotlin("multiplatform") version "2.3.20"
}

kotlin {
    macosArm64("native") {
        binaries {
            // Standalone executable (./gradlew runDebugExecutableNative)
            executable {
                entryPoint = "main"
            }
            // Framework for Swift host (./gradlew linkDebugFrameworkNative)
            framework {
                baseName = "KNGCRepro"
                isStatic = false
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
        }
    }
}
