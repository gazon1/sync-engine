// Standalone external consumer of the public JitPack coordinates.
// Used by scripts/test-jitpack-consumer.sh; no repository module is on the classpath.
plugins {
    kotlin("jvm") version "2.4.10" apply false
    id("com.android.library") version "9.5.0" apply false
}
