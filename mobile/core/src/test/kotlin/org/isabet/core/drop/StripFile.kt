package org.isabet.core.drop

import org.isabet.core.Box
import org.isabet.core.Point
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream

/**
 * Hands on what a recording of trial mode (NAME.bin.gz, little endian) holds, in
 * its order: 'S' tNs i64, frame number, x0, y0, width, height i32, grey bytes; 'T'
 * tNs i64, tip x, y and bottle x1, y1, x2, y2 f64; 'X' the same for a tip the phone
 * skipped (here it is not); 'G' (gravity, 32 bytes) and 'D' (36 bytes) are left out.
 */
internal fun readStrips(file: File, onStrip: (GreyStrip) -> Unit, onTip: (tNs: Long, tip: Point, bottle: Box) -> Unit) {
    DataInputStream(GZIPInputStream(file.inputStream(), 1 shl 16).buffered(1 shl 16)).use { f ->
        fun buf(n: Int) = ByteBuffer.wrap(ByteArray(n).also(f::readFully)).order(ByteOrder.LITTLE_ENDIAN)
        while (true) {
            when (val kind = f.read()) {
                -1 -> break
                'S'.code -> {
                    val b = buf(28)
                    val t = b.long
                    b.int
                    val x = b.int
                    val y = b.int
                    val w = b.int
                    val h = b.int
                    onStrip(GreyStrip(t, x, y, w, h, ByteArray(w * h).also(f::readFully)))
                }
                'T'.code, 'X'.code -> {
                    val b = buf(56)
                    onTip(b.long, Point(b.double, b.double), Box(b.double, b.double, b.double, b.double, 1.0, "bottle"))
                }
                'G'.code -> buf(32)
                'D'.code -> buf(36)
                else -> error("bad record $kind in ${file.name}")
            }
        }
    }
}
