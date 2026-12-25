// The standalone external consumer of the published artifacts.
// Used by scripts/test-local-consumer.sh; no module of the library is on the classpath.
plugins {
    kotlin("jvm") version "2.4.10" apply false
    id("com.android.library") version "9.5.0" apply false
}
