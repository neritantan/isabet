package org.isabet.core

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Writing a file all or nothing: a crash leaves the old file or the new one, never half of one. */
internal object AtomicFile {
    fun write(file: File, text: String) {
        Files.createDirectories(file.parentFile.toPath())
        val tmp = File(file.path + ".tmp")
        FileOutputStream(tmp).use {
            it.write(text.toByteArray())
            it.fd.sync()
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}
