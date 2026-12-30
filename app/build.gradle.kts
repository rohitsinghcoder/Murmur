import org.jetbrains.kotlin.gradle.dsl.JvmTarget


plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.murmur.app"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.murmur.app"
        minSdk = 29
        targetSdk = 36
        versionCode = 31
        versionName = "3.0-beta.28"
        applicationIdSuffix = ".beta"
        // sherpa-onnx ships native libs for several ABIs; the phone only needs arm64.
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    packaging {
        // Store native libraries as real files: the NPU runtime (libQnnHtpV81Skel.so) is loaded
        // by the phone's DSP from the app's library folder, which can't read inside the APK.
        jniLibs.useLegacyPackaging = true
        // libsherpa-onnx-jni.so links directly against libonnxruntime.so (verified via ELF refs);
        // the C/C++ standalone wrapper libs in the CPU AAR are unused (~5.3 MB saved).
        jniLibs.excludes += setOf(
            "**/libsherpa-onnx-c-api.so",
            "**/libsherpa-onnx-cxx-api.so",
        )
        resources.excludes += setOf(
            "META-INF/*.version",
            "META-INF/CHANGES",
            "META-INF/README.md",
            "DebugProbesKt.bin",
            "kotlin/**/*.kotlin_builtins",
        )
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.08.00")
    implementation(composeBom)
    // The NPU build (scripts/fetch-deps.sh --npu) adds Qualcomm's QNN runtime to sherpa-onnx.
    val qnnAar = file("libs/sherpa-onnx-2.0.2-qnn.aar")
    implementation(files(if (qnnAar.exists()) qnnAar else file("libs/sherpa-onnx-2.0.2.aar")))
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui")
    debugImplementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.apache.commons:commons-compress:1.28.0")
    testImplementation("org.json:json:20250517")
    testImplementation("junit:junit:4.13.2")
}
