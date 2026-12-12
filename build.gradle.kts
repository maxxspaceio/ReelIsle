import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose)
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.mediamp.all)
    implementation(libs.coil.compose)
    implementation(libs.sqlite.bundled)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.sse)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.json)
    implementation(libs.kotlinx.coroutines)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.zxing.core)
    // Local AI inference; the jar bundles win-x64/linux-x64/macOS native libs.
    implementation(libs.onnxruntime)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.ktor.server.test.host)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test { useJUnitPlatform() }

compose.desktop {
    application {
        mainClass = "dev.reelisle.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Exe)
            packageName = "ReelIsle"
            packageVersion = "0.1.0"
            description = "ReelIsle local image and video manager"
            vendor = "MaxxSpace"
            windows {
                menuGroup = "ReelIsle"
                perUserInstall = true
            }
        }
    }
}
