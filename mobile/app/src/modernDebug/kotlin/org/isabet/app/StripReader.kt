package org.isabet.app

import org.isabet.core.Box
import org.isabet.core.Point
import org.isabet.core.drop.GreyStrip
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream

/**
 * Reads a [StripRecorder] file (NAME.bin, or NAME.bin.gz) in its order. A last
 * record that was cut off is left out.
 */
object StripReader {
    fun read(file: File, onStrip: (GreyStrip) -> Unit, onTip: (tNs: Long, tip: Point, bottle: Box) -> Unit) {
        val raw = file.inputStream().buffered(1 shl 16)
        DataInputStream(if (file.name.endsWith(".gz")) GZIPInputStream(raw, 1 shl 16).buffered(1 shl 16) else raw).use { f ->
            fun buf(n: Int) = ByteBuffer.wrap(ByteArray(n).also(f::readFully)).order(ByteOrder.LITTLE_ENDIAN)
            try {
                while (true) {
                    when (val kind = f.read()) {
                        -1 -> return
                        'S'.code -> {
                            val b = buf(28)
                            val t = b.long
                            b.int // frame number
                            val (x0, y0, w, h) = List(4) { b.int }
                            onStrip(GreyStrip(t, x0, y0, w, h, ByteArray(w * h).also(f::readFully)))
                        }
                        'T'.code, 'X'.code -> { // X: skipped on the phone; here nothing is skipped
                            val b = buf(56)
                            onTip(b.long, Point(b.double, b.double), Box(b.double, b.double, b.double, b.double, 1.0, "bottle"))
                        }
                        'G'.code -> buf(32) // gravity: not used by the finder
                        'D'.code -> buf(36)
                        else -> error("bad record $kind in ${file.name}")
                    }
                }
            } catch (_: EOFException) {
                // stopped while writing the last record
            }
        }
    }
}
