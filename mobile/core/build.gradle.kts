// :core is pure Kotlin/JVM: the measures, state machine and alert manager
// (docs/plan.md WP7), tested against shared/ without a phone.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test {
    useJUnitPlatform()
    // The repo's shared/ folder (contracts, rules, alerts, scenarios).
    systemProperty("isabet.shared", rootProject.projectDir.resolve("../shared").canonicalPath)
}
