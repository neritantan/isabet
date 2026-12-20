package org.isabet.app.camera

import android.hardware.HardwareBuffer

/**
 * Binds camera HardwareBuffers to the GL thread's external texture without a
 * copy (EGLImage, JNI: src/main/cpp/hwbuffer_gl.c). One EGLImage per buffer,
 * kept by buffer id, as the camera cycles through a fixed set of buffers.
 * GL thread only.
 */
class HwBufferImporter {
    private val images = HashMap<Long, Long>()

    /** Binds [hb] to the currently bound GL_TEXTURE_EXTERNAL_OES; false if it failed. */
    fun bind(hb: HardwareBuffer): Boolean {
        val img = images.getOrPut(hb.id) { nativeCreate(hb) }
        return img != 0L && nativeBind(img)
    }

    val count: Int get() = images.size

    fun release() {
        images.values.forEach { if (it != 0L) nativeDestroy(it) }
        images.clear()
    }

    private companion object {
        init {
            System.loadLibrary("isabet_hwbuffer")
        }

        @JvmStatic external fun nativeCreate(hb: HardwareBuffer): Long
        @JvmStatic external fun nativeBind(image: Long): Boolean
        @JvmStatic external fun nativeDestroy(image: Long)
    }
}
