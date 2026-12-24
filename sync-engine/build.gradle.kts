plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.kover)
    alias(libs.plugins.detekt)
}

kotlin {
    explicitApi()
    jvmToolchain(21)
    jvm()
    android {
        namespace = "io.github.gazon1.syncengine.engine"
        compileSdk = 36
        minSdk = 23
    }
    sourceSets {
        commonMain.dependencies {
            api(project(":sync-contract"))
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
