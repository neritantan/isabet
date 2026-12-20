// :app: camera, MediaPipe and screens (docs/plan.md WP7). AGP 9 compiles the
// Kotlin sources itself (built-in Kotlin), no separate Kotlin plugin.
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "org.isabet.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.isabet.app"
        // 28 (Android 9): MediaPipe tasks-vision 1.5.0 needs it; playback's
        // MediaMetadataRetriever.getFrameAtIndex does too (docs/plan.md WP7).
        minSdk = 28
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    // JNI for the Camera2 high-speed path (camera HardwareBuffer -> GL, no copy).
    ndkVersion = "30.0.16248370"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "4.1.2"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    // face_landmarker.task is copied in by `make android` (not in git); MediaPipe
    // reads it from the APK, so keep it uncompressed.
    androidResources {
        noCompress += "task"
    }

    // The alert sounds straight from the repo's shared/audio (one source, no
    // copy): assets tr/<alert>.wav. Kept uncompressed for SoundPool's openFd.
    sourceSets.getByName("main").assets.srcDir(rootProject.projectDir.resolve("../shared/audio"))
    androidResources.noCompress += "wav"
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.core.ktx)
    implementation(libs.camera.core)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    implementation(libs.mediapipe.tasks.vision)
    // Stand-in runner for the small per-frame model (bench, docs/plan.md T5).
    // Only the bench's stand-in crop model (OnnxCropModel, debug source set) uses it.
    debugImplementation(libs.onnxruntime.android)
}
