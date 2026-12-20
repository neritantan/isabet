package org.isabet.core

import java.io.File

/** The repo's shared/ folder: the contracts :core must follow (shared/contracts/README.md). */
object Shared {
    /** The scenario files the Kotlin port must reproduce exactly. */
    fun scenarios(shared: File): List<File> =
        shared.resolve("fixtures/scenarios").listFiles { f -> f.extension == "json" }
            ?.sortedBy { it.name }
            .orEmpty()
}
