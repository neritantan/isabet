// :core is pure Kotlin/JVM: the guidance logic (state machine, alert manager,
// aiming geometry), a port of app/src/isabet/guidance and measures/aim, scale
// (docs/plan.md WP7). Tested against shared/ scenarios without a phone.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(21)
}

// rules.json and alerts.json come straight from the repo's shared/ folder, the
// fake-marker presets from app/src/isabet/infer/presets (one source each, no
// copy): packed as classpath resources rules/..., alerts/..., presets/..., so the
// app gets them inside the :core jar.
sourceSets {
    main {
        resources {
            srcDir(rootProject.projectDir.resolve("../shared"))
            // the fake-marker presets, from the Python side (their one source)
            srcDir(rootProject.projectDir.resolve("../app/src/isabet/infer"))
            include("rules/*.json", "alerts/alerts.json", "presets/*.json")
        }
    }
}

dependencies {
    // Only the JSON tree (Json.parseToJsonElement): no compiler plugin needed.
    implementation(libs.kotlinx.serialization.json)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test {
    useJUnitPlatform()
    // The repo's shared/ folder (contracts, rules, alerts, scenarios).
    systemProperty("isabet.shared", rootProject.projectDir.resolve("../shared").canonicalPath)
    // The data folder: the tip models' references (android_ref) live only there;
    // TipRefTest is skipped where they are missing (CI).
    systemProperty("isabet.data", System.getenv("ISABET_DATA") ?: "/srv/isabet-data")
    // TipRefTest prints its largest difference per case.
    testLogging { showStandardStreams = true }
    inputs.dir(rootProject.projectDir.resolve("../shared/fixtures/scenarios"))
}
