plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.overdose.player"
    compileSdk = 35
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.overdose.music"
        minSdk = 26
        targetSdk = 35
        versionCode = 12
        versionName = "0.7.1"

        ndk {
            abiFilters += listOf(providers.gradleProperty("overdoseAbi").orElse("arm64-v8a").get())
        }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DOVERDOSE_BUILD_CLI=OFF",
                    "-DOVERDOSE_BUILD_TESTS=OFF",
                    "-DOVERDOSE_ENABLE_SOXR=ON",
                    "-DOVERDOSE_BUILD_ANDROID_JNI=ON"
                )
            }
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

    externalNativeBuild {
        cmake {
            path = file("../../CMakeLists.txt")
            version = "3.31.6"
        }
    }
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
