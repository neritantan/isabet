import java.security.MessageDigest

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

    // "device": the build for every phone test and the demo. The debug build's
    // code, test screens and signing key, but not debuggable: ART then runs
    // without CheckJNI, which aborts on a MindSpore Lite 2.11.0 JNI bug
    // (GetIntField on the boolean Model.isModelSharePtr, still on master; the
    // low byte read is the boolean, right on arm64). Also closer to the shipped
    // app's speed. docs/notes/android-real-tip.md, "MindSpore JNI bug".
    buildTypes {
        create("device") {
            initWith(getByName("debug"))
            isDebuggable = false
            isJniDebuggable = false
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "debug"
        }
    }
    sourceSets.getByName("device") {
        kotlin.srcDir("src/debug/kotlin")
        manifest.srcFile("src/debug/AndroidManifest.xml")
    }

    // Two apps from one code base, installable side by side; only the screen
    // differs (src/<flavor>). Models, camera, tip pipeline, :core, sounds and the
    // cloud client are shared (src/main). Each app keeps its own data, so its
    // own cloud key (docs/notes/android-cloud-client.md).
    //  - classic: "İsabet Test", the technical screen (boxes, eye lines, numbers),
    //    the debug app; org.isabet.app, the id the phone already has.
    //  - modern: "İsabet", the new screen (docs/android-ui.md); org.isabet.app.modern.
    flavorDimensions += "ui"
    productFlavors {
        create("classic") {
            dimension = "ui"
            applicationId = "org.isabet.app"
        }
        create("modern") {
            dimension = "ui"
            applicationId = "org.isabet.app.modern"
        }
    }
    // The fake-data screen gallery: modern's debug and device builds only.
    sourceSets.maybeCreate("modernDevice").apply {
        kotlin.srcDir("src/modernDebug/kotlin")
        manifest.srcFile("src/modernDebug/AndroidManifest.xml")
        assets.srcDir("src/modernDebug/assets")
    }

    // ONNX Runtime (debug only: the bench's stand-in crop model) ships for 4 ABIs,
    // ~115 MB more; it is kept for arm64-v8a only, the phones the bench runs on.
    // MediaPipe keeps every ABI.
    packaging {
        jniLibs {
            excludes += listOf("armeabi-v7a", "x86", "x86_64").flatMap { abi ->
                listOf("lib/$abi/libonnxruntime.so", "lib/$abi/libonnxruntime4j_jni.so")
            }
            // MindSpore Lite: inference only (no on-device training libraries),
            // arm64-v8a only (the AAR also carries armeabi-v7a).
            excludes += listOf("lib/*/libmindspore-lite-train.so", "lib/*/libmindspore-lite-train-jni.so")
            excludes += listOf("lib/armeabi-v7a/libmindspore-lite.so", "lib/armeabi-v7a/libmindspore-lite-jni.so")
            // OpenCV (the drop finder's image step) for arm64-v8a only: 33 MB per
            // ABI. Elsewhere the library does not load and the Kotlin code runs.
            excludes += listOf("armeabi-v7a", "x86", "x86_64").flatMap { abi ->
                listOf("lib/$abi/libopencv_java5.so", "lib/$abi/libc++_shared.so")
            }
            // The C++ runtime (libc++_shared.so) in the APK is OpenCV's, NDK r27; no
            // other library brings one (MindSpore Lite 2.11.0 has its own inside). No
            // pickFirsts: should a second one appear, the build stops and we compare.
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
    // The tip models are memory-mapped from the APK (MindSpore Model.build(MappedByteBuffer)).
    androidResources.noCompress += "ms"
}

// The real-bottle tip models (sise -> crop -> uc), frozen: not in git. Staged as
// assets tip/ from $ISABET_DATA/models/real_v2 after checking each file's
// sha256 against FROZEN.json there (the build fails on a mismatch). Without the
// folder (CI) the app builds without them and says so on screen.
//
// Next to them, as a switch, the 640 x 384 sise from $ISABET_DATA/models/sise_640x384
// (the same weights, the grey bands cut; an experiment, not in FROZEN.json): checked
// against that package's own SHA256SUMS, staged as tip/sise_384.ms with its sha256
// in tip/sise_384.sha256. Without the package the app has no such switch.
abstract class StageTipModels : DefaultTask() {
    @get:Internal
    abstract val sourceDir: DirectoryProperty

    @get:Internal
    abstract val sise384Dir: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val inputs: FileCollection
        get() = sourceDir.asFileTree.matching { FILES.values.forEach { include(it) }; include("FROZEN.json") }

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val inputs384: FileCollection
        get() = sise384Dir.asFileTree.matching { include(SISE_384, "SHA256SUMS") }

    @get:OutputDirectory
    abstract val outDir: DirectoryProperty

    @TaskAction
    fun stage() {
        val src = sourceDir.get().asFile
        val out = outDir.get().asFile.resolve("tip")
        out.deleteRecursively()
        val frozen = src.resolve("FROZEN.json")
        if (!frozen.isFile) {
            logger.warn("tip models: no $frozen, the app is built without them")
            return
        }
        @Suppress("UNCHECKED_CAST")
        val sums = (groovy.json.JsonSlurper().parse(frozen) as Map<String, Any>)["sha256"] as Map<String, String>
        out.mkdirs()
        for ((asset, rel) in FILES) {
            val f = src.resolve(rel)
            val want = sums[rel] ?: throw GradleException("FROZEN.json has no sha256 for $rel")
            val got = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
            if (got != want) throw GradleException("$rel: sha256 $got, FROZEN.json says $want")
            f.copyTo(out.resolve(asset))
        }
        frozen.copyTo(out.resolve("FROZEN.json"))
        stage384(out)
    }

    private fun stage384(out: java.io.File) {
        val dir = sise384Dir.get().asFile
        val sums = dir.resolve("SHA256SUMS")
        if (!sums.isFile) {
            logger.warn("sise 640x384: no $sums, the app is built without it")
            return
        }
        val want = sums.readLines().map { it.trim().split(Regex("\\s+"), limit = 2) }
            .firstOrNull { it.size == 2 && it[1].removePrefix("*") == SISE_384 }
            ?.get(0) ?: throw GradleException("$sums has no sha256 for $SISE_384")
        val f = dir.resolve(SISE_384)
        val got = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
        if (got != want) throw GradleException("$SISE_384: sha256 $got, SHA256SUMS says $want")
        f.copyTo(out.resolve("sise_384.ms"))
        out.resolve("sise_384.sha256").writeText(got)
    }

    companion object {
        /** Asset name -> path under real_v2 (ANDROID.md section 2: the raw.ms files, never nmsfree.ms). */
        val FILES = mapOf(
            "sise.ms" to "sise/sise_real640/mindspore/sise_real640_640_raw.ms",
            "uc.ms" to "uc/mindspore/uc_box25_nomos_320_raw.ms",
        )

        /** The 640 x 384 sise, under models/sise_640x384. */
        const val SISE_384 = "sise/sise_real640_640x384_raw.ms"
    }
}

// The weights of the drop finder's second way (:core TraceFinder; trial mode with
// `--es drop_finder trace`): version 1, frozen on 2026-12-30. They were learned from
// recordings of a face, so they are not in git. Staged as drop/surum1.bin from
// $ISABET_DATA/models/drop_trace when the sha256 is that of version 1, else the build
// fails. Without the file (CI) the app is built without them and says so in its log.
abstract class StageDropModel : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val model: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outDir: DirectoryProperty

    @TaskAction
    fun stage() {
        val out = outDir.get().asFile.resolve("drop")
        out.deleteRecursively()
        val f = model.singleFile
        if (!f.isFile) {
            logger.warn("drop trace: no $f, the app is built without it")
            return
        }
        val got = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
        if (got != SHA256) throw GradleException("$f: sha256 $got, version 1 has $SHA256")
        f.copyTo(out.resolve(f.name))
    }

    private companion object {
        const val SHA256 = "41cc2b7c0b0cdb23aa5beba25e89fe614a672c364c073c1c3a8e3168e802d48c"
    }
}

val tipModelDir = file(System.getenv("ISABET_DATA") ?: "/srv/isabet-data").resolve("models/real_v2")

val stageDropModel = tasks.register<StageDropModel>("stageDropModel") {
    model.from(tipModelDir.resolve("../drop_trace/surum1.bin"))
    outDir.set(layout.buildDirectory.dir("generated/dropAssets"))
}

val stageTipModels = tasks.register<StageTipModels>("stageTipModels") {
    sourceDir.set(tipModelDir)
    sise384Dir.set(tipModelDir.resolve("../sise_640x384"))
    outDir.set(layout.buildDirectory.dir("generated/tipAssets"))
}

// The MindSpore Lite AAR out of the official android-aarch64 release tarball,
// checked against the AAR's sha256 (docs/notes/android-real-tip.md).
val mindSporeTarball = tipModelDir.resolve("mindspore-lite-2.11.0-android-aarch64.tar.gz")
val mindSporeDir = layout.buildDirectory.dir("mindspore")
val mindSporeAar = mindSporeDir.map { it.file("mindspore-lite-2.11.0.aar") }
val mindSporeSha256 = "72918c79b07dcd83da63455d67466eac21a62a783a9e7d970fe040f0e8fa34ca"
val extractMindSpore = tasks.register<Copy>("extractMindSpore") {
    from(tarTree(mindSporeTarball)) {
        include("*/mindspore-lite-2.11.0.aar")
        eachFile { path = name }
    }
    includeEmptyDirs = false
    into(mindSporeDir)
    val aar = mindSporeAar
    val want = mindSporeSha256
    doLast {
        val f = aar.get().asFile
        val got = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
        if (got != want) {
            f.delete()
            throw GradleException("mindspore-lite-2.11.0.aar: sha256 $got, expected $want")
        }
    }
}

androidComponents {
    onVariants { v ->
        v.sources.assets?.addGeneratedSourceDirectory(stageTipModels, StageTipModels::outDir)
        v.sources.assets?.addGeneratedSourceDirectory(stageDropModel, StageDropModel::outDir)
    }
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
    // The drop finder's image step (OpenCvBackground): the same OpenCV version as
    // the Python reference (cv2 5.1.0), since the decisions must be the same.
    implementation(libs.opencv)
    // MindSpore Lite 2.11.0 (arm64), the runtime the tip models were converted for:
    // not on Maven, and over the repo's file size limit, so taken from the release
    // tarball next to the models (extractMindSpore). Without it (CI) the code compiles
    // against :mindspore-stub and the APK has no tip models nor runtime.
    if (mindSporeTarball.isFile) {
        implementation(files(mindSporeAar).builtBy(extractMindSpore))
    } else {
        compileOnly(project(":mindspore-stub"))
    }
    // Stand-in runner for the small per-frame model (bench, docs/plan.md T5).
    // Only the bench's stand-in crop model (OnnxCropModel, debug source set) uses it.
    debugImplementation(libs.onnxruntime.android)
    "deviceImplementation"(libs.onnxruntime.android)
}
