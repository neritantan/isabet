// Compile-time stand-in for the MindSpore Lite 2.11.0 Java API (only what
// :app calls, same signatures and constants as the AAR's mindspore-lite-java.jar).
// Used only when the real AAR is not available (CI has no data folder); it is
// never packaged, and every method throws.
plugins {
    `java-library`
}

java {
    toolchain { languageVersion.set(JavaLanguageVersion.of(21)) }
}
