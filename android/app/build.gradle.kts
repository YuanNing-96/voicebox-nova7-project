plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Default: resolve sherpa-onnx from JitPack.
// Offline/archive build: gradle -PuseLocalSherpaAar=true assembleDebug
// (uses ../vendor/sherpa-onnx-v2.0.4.aar; vendor/ is gitignored).
val useLocalSherpaAar = (findProperty("useLocalSherpaAar") as? String)?.toBoolean() ?: false

android {
    namespace = "com.voicebox.app"
    compileSdk = 35
    // SDK is assembled manually (no sdkmanager); pin the build-tools dir name
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.voicebox.app"
        minSdk = 31
        targetSdk = 35
        versionCode = 12
        versionName = "0.9.2-ggml"

        // Target device: Huawei nova7 (arm64-v8a only); avoids packaging other
        // ABI variants from the sherpa-onnx AAR.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    packaging {
        jniLibs {
            // extract native libs to nativeLibraryDir so the app can exec the CLI
            useLegacyPackaging = true
        }
    }

    buildFeatures {
        aidl = true
    }

    androidResources {
        // Keep ONNX files uncompressed if they are bundled in a future build.
        noCompress += "onnx"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // sherpa-onnx 2.0.4 (Apache-2.0). Default from JitPack; an offline AAR can be
    // kept in vendor/ and selected with -PuseLocalSherpaAar=true.
    if (useLocalSherpaAar) {
        val localAar = rootProject.file("../vendor/sherpa-onnx-v2.0.4.aar")
        require(localAar.isFile) {
            "useLocalSherpaAar=true but ${localAar.absolutePath} is missing; see docs/BUILD.md"
        }
        implementation(files(localAar))
    } else {
        implementation("com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v2.0.4")
    }
    implementation("org.nanohttpd:nanohttpd:2.3.1")
}
