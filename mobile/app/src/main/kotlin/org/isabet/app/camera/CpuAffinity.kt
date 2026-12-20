package org.isabet.app.camera

import java.io.File

/** CPU topology and thread pinning (JNI: src/main/cpp/cpu_affinity.c). */
object CpuAffinity {
    init {
        System.loadLibrary("isabet_hwbuffer")
    }

    @JvmStatic private external fun nativePin(mask: Long): Int

    /** Max clock (kHz) of each CPU, from sysfs; empty if unreadable. */
    val maxKhz: List<Long> by lazy {
        (0 until Runtime.getRuntime().availableProcessors()).map { c ->
            File("/sys/devices/system/cpu/cpu$c/cpufreq/cpuinfo_max_freq").takeIf { it.canRead() }
                ?.readText()?.trim()?.toLongOrNull() ?: 0L
        }
    }

    /** Mask of every CPU faster than the slowest cluster (the "big" cores). */
    val bigMask: Long by lazy {
        val min = maxKhz.filter { it > 0 }.minOrNull() ?: 0L
        maxKhz.withIndex().filter { it.value > min }.fold(0L) { m, c -> m or (1L shl c.index) }
    }

    /** Pins the calling thread (and threads it creates later) to [mask]; true on success. */
    fun pin(mask: Long): Boolean = mask != 0L && nativePin(mask) == 0
}
