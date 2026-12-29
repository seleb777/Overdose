import org.gradle.internal.os.OperatingSystem

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val overdoseAbi = providers.gradleProperty("overdoseAbi").orElse("arm64-v8a").get()
val rustTarget = when (overdoseAbi) {
    "arm64-v8a" -> "aarch64-linux-android"
    "armeabi-v7a" -> "armv7-linux-androideabi"
    "x86_64" -> "x86_64-linux-android"
    "x86" -> "i686-linux-android"
    else -> error("Unsupported overdoseAbi: $overdoseAbi")
}
val rustJniLibsDir = layout.buildDirectory.dir("generated/rustJniLibs")

android {
    namespace = "com.overdose.player"
    compileSdk = 35
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.overdose.music"
        minSdk = 26
        targetSdk = 35
        versionCode = 13
        versionName = "0.8.0"

        ndk {
            abiFilters += listOf(overdoseAbi)
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDir(rustJniLibsDir)
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        // Install the design preview alongside Overdose with its own preferences and data.
        create("tide") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            versionNameSuffix = "-tide"
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

val buildRustJni by tasks.registering {
    group = "build"
    description = "Compile crates/overdose-jni into liboverdose_jni.so for $overdoseAbi ($rustTarget)"

    val workspaceRoot = rootProject.projectDir.parentFile
    val outSo = rustJniLibsDir.map { it.file("$overdoseAbi/liboverdose_jni.so") }
    inputs.files(
        fileTree(workspaceRoot.resolve("crates")) {
            include("**/*.rs", "**/Cargo.toml")
        },
        workspaceRoot.resolve("Cargo.toml"),
        workspaceRoot.resolve("Cargo.lock")
    )
    outputs.file(outSo)

    doLast {
        val ndkDir = android.ndkDirectory
        val os = OperatingSystem.current()
        val hostTag = when {
            os.isLinux -> "linux-x86_64"
            os.isWindows -> "windows-x86_64"
            os.isMacOsX -> if (System.getProperty("os.arch") == "aarch64") "darwin-arm64" else "darwin-x86_64"
            else -> error("Unsupported host OS for Android NDK")
        }
        val clangPrefix = when (overdoseAbi) {
            "arm64-v8a" -> "aarch64-linux-android26-clang"
            "armeabi-v7a" -> "armv7a-linux-androideabi26-clang"
            "x86_64" -> "x86_64-linux-android26-clang"
            "x86" -> "i686-linux-android26-clang"
            else -> error("Unsupported ABI: $overdoseAbi")
        }
        val ext = if (os.isWindows) ".cmd" else ""
        val binDir = ndkDir.resolve("toolchains/llvm/prebuilt/$hostTag/bin")
        val linker = binDir.resolve("$clangPrefix$ext")
        val ar = binDir.resolve("llvm-ar${if (os.isWindows) ".exe" else ""}")
        val targetEnvKey = rustTarget.uppercase().replace('-', '_')

        exec {
            workingDir = workspaceRoot
            environment("CARGO_TARGET_${targetEnvKey}_LINKER", linker.absolutePath)
            environment("CARGO_TARGET_${targetEnvKey}_AR", ar.absolutePath)
            environment("CARGO_TARGET_${targetEnvKey}_RUSTFLAGS", "-C link-arg=-Wl,-z,max-page-size=16384")
            environment("CC_${rustTarget.replace('-', '_')}", linker.absolutePath)
            commandLine("cargo", "build", "-p", "overdose-jni", "--release", "--target", rustTarget)
        }

        val builtSo = workspaceRoot.resolve("target/$rustTarget/release/liboverdose_jni.so")
        val destSo = outSo.get().asFile
        destSo.parentFile.mkdirs()
        builtSo.copyTo(destSo, overwrite = true)
    }
}

tasks.named("preBuild") {
    dependsOn(buildRustJni)
}

// Keep the preview's existing data and installation separate from stable releases.
androidComponents.onVariants(androidComponents.selector().withBuildType("tide")) {
    it.applicationId.set("com.overdose.player.tide")
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // Microsoft ONNX Runtime for real Meta HTDemucs v4 neural stem separation
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
}
