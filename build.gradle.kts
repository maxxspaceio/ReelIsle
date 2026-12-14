import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose)
}

kotlin { jvmToolchain(21) }

val onnxFull by configurations.creating
dependencies { onnxFull(libs.onnxruntime) }

tasks.register<Jar>("stripOnnxRuntime") {
    archiveFileName.set("onnxruntime-stripped.jar")
    destinationDirectory.set(layout.buildDirectory.dir("stripped"))
    from({ zipTree(onnxFull.singleFile) }) {
        exclude("ai/onnxruntime/native/osx-x64/**")
        exclude("ai/onnxruntime/native/osx-aarch64/**")
        exclude("ai/onnxruntime/native/linux-aarch64/**")
    }
}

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
    // Local AI inference. The upstream jar bundles ~274 MiB of natives
    // (macOS dSYM alone ~221 MiB); compile against it, ship a stripped
    // win-x64 + linux-x64 jar, keep the full jar for tests only.
    compileOnly(libs.onnxruntime)
    runtimeOnly(files(tasks.named("stripOnnxRuntime")))
    testImplementation(libs.onnxruntime)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.ktor.server.test.host)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test { useJUnitPlatform() }

tasks.register("verifyStrippedOnnx") {
    dependsOn("stripOnnxRuntime")
    doLast {
        val jar = layout.buildDirectory.file("stripped/onnxruntime-stripped.jar").get().asFile
        val names = ZipFile(jar).use { zip ->
            zip.entries().toList().map { it.name }
        }
        check(names.any { it.contains("native/win-x64/") && it.endsWith(".dll") }) {
            "stripped ONNX jar missing win-x64 native"
        }
        check(names.none { it.contains("osx-") || it.contains("aarch64") }) {
            "stripped ONNX jar still contains macOS/aarch64 natives"
        }
        println("ONNX stripped jar: ${jar.length()} bytes, ${names.size} entries")
    }
}
tasks.named("check") { dependsOn("verifyStrippedOnnx") }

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
                shortcut = true
                perUserInstall = true
                iconFile.set(project.file("packaging/reelisle.ico"))
            }
            macOS {
                iconFile.set(project.file("packaging/reelisle.icns"))
            }
            linux {
                iconFile.set(project.file("src/main/resources/icons/icon-256.png"))
            }
        }
    }
}
