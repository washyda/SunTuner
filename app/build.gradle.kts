import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.washy.sm8750.tuner"
    compileSdk = 37
    ndkVersion = "27.3.13750724"

    defaultConfig {
        applicationId = "io.washy.sm8750.tuner"
        minSdk = 30
        targetSdk = 36
        versionCode = providers.gradleProperty("releaseVersionCode").orElse("29").get().toInt()
        versionName = providers.gradleProperty("releaseVersionName").orElse("0.6.6").get()
    }

    buildTypes {
        if (providers.gradleProperty("sideBySideTest").orNull == "true") {
            configureEach {
                applicationIdSuffix = ".test"
                versionNameSuffix = "-test"
                resValue("string", "app_name", "SunTuner 测试版")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))

            ndk {
                abiFilters += "arm64-v8a"
            }
        }
    }

    buildFeatures {
        compose = true
        resValues = true
    }

    bundle {
        language {
            enableSplit = false
        }
    }
}

val local = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}
val ndk = providers.environmentVariable("ANDROID_NDK_HOME").orElse(
    provider {
        val sdk = local.getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME")
            ?: System.getenv("ANDROID_SDK_ROOT") ?: error("Set sdk.dir or ANDROID_HOME.")
        "$sdk/ndk/${android.ndkVersion}"
    },
)
val generatedAssets = layout.buildDirectory.dir("generated/tuner-assets")
val kernelPrebuilts = rootProject.file("kernel/prebuilt")
val backendModules = listOf(
    "sm8750/acd-observer.ko",
    "sm8750/pvc-corr-ro.ko",
    "sm8750/qcom-scmi-ro.ko",
    "sm8750/stress-qos.ko",
    "sm8850/android16-5-4k/qcom-scmi-ro.ko",
    "sm8850/android16-5-4k/stress-qos.ko",
    "sm8850/android16-6-4k/qcom-scmi-ro.ko",
    "sm8850/android16-6-4k/stress-qos.ko",
    "sm89xx/android17-5-4k/qcom-scmi-ro.ko",
    "sm89xx/android17-5-4k/stress-qos.ko",
)
val generateBackend by tasks.registering(Sync::class) {
    // Own the complete generated asset tree so Sync also removes legacy flat modules.
    into(generatedAssets)
    // Gradle ignores files added to output directories between builds.
    val expected = backendModules.map { "backend/modules/$it" }.toSet()
    outputs.upToDateWhen {
        val root = generatedAssets.get().asFile
        root.walkTopDown().none { it.isFile && it.relativeTo(root).invariantSeparatorsPath !in expected }
    }
    from(kernelPrebuilts) {
        include(backendModules)
        into("backend/modules")
    }
    doFirst {
        backendModules.forEach { path ->
            val module = kernelPrebuilts.resolve(path)
            check(module.isFile) { "Missing kernel module: $module" }
        }
    }
}
val generatedNativeAssets = layout.buildDirectory.dir("generated/tuner-native-assets")
fun registerNativeBinary(
    taskName: String,
    sourcePath: String,
    assetName: String,
    extraFlags: List<String> = emptyList(),
    extraSources: List<String> = emptyList(),
) = tasks.register<Exec>(taskName) {
    val sources = (listOf(sourcePath) + extraSources).map(::file)
    val binary = generatedNativeAssets.map { it.file("backend/$assetName") }
    inputs.files(sources)
    inputs.property("extraFlags", extraFlags)
    inputs.property("ndkPath", ndk)
    outputs.file(binary)
    doFirst {
        val toolchains = file("${ndk.get()}/toolchains/llvm/prebuilt")
        val host = toolchains.listFiles()?.singleOrNull { it.isDirectory }
            ?: error("Install NDK ${android.ndkVersion} or set ANDROID_NDK_HOME.")
        binary.get().asFile.parentFile.mkdirs()
        val clang = host.resolve("bin/clang" + if (System.getProperty("os.name").startsWith("Windows")) ".exe" else "")
        commandLine(
            listOf(
                clang.absolutePath, "--target=aarch64-linux-android30", "-std=c17",
                "-O3", "-Wall", "-Wextra", "-Werror", "-fPIE", "-pie", "-Wl,-z,max-page-size=16384",
            ) + extraFlags + sources.map { it.absolutePath } + listOf("-o", binary.get().asFile.absolutePath),
        )
    }
}

val buildLoadWorker = registerNativeBinary(
    "buildLoadWorker", "src/main/cpp/load.c", "load", listOf("-pthread"),
    listOf("src/main/cpp/openblas/sgemm_kernel_16x4.S"),
)
val buildCdtTool = registerNativeBinary(
    "buildCdtTool", "src/main/cpp/cdt_tool.c", "cdt_tool",
    extraSources = listOf("src/main/cpp/cdt_fdt.c"),
).also { task -> task.configure { inputs.file("src/main/cpp/cdt_fdt.h") } }
val buildCrashLogFilter = registerNativeBinary("buildCrashLogFilter", "src/main/cpp/crash_log_filter.c", "crash_log_filter")
val buildCprRailsTool = registerNativeBinary("buildCprRailsTool", "src/main/cpp/cpr_rails_tool.c", "cpr_rails_tool")
android.sourceSets["main"].assets.directories.addAll(listOf(generatedAssets.get().asFile.path, generatedNativeAssets.get().asFile.path))
tasks.named("preBuild") { dependsOn(generateBackend, buildLoadWorker, buildCdtTool, buildCrashLogFilter, buildCprRailsTool) }

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
