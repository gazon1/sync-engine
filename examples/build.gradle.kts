plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kover)
    alias(libs.plugins.detekt)
    application
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(project(":sync-engine"))
}

application {
    mainClass = "io.github.gazon1.syncengine.examples.BasicExampleKt"
}
