package org.isabet.core.tip

import org.isabet.core.Box

/** A model run: NCHW float input in, raw [1, 5, N] output out. */
fun interface ModelRun {
    fun run(input: FloatArray): FloatArray
}

/** The tip in frame pixels: its box from uc and the box's centre, the tip point. */
data class Tip(val box: Box) {
    val x: Double get() = (box.x1 + box.x2) / 2
    val y: Double get() = (box.y1 + box.y2) / 2
    val score: Double get() = box.score
}

/**
 * sise -> crop -> uc on upright RGB frames (ANDROID.md sections 3 to 6). The
 * two halves run on different threads at different rates, each with its own
 * instance (buffers are reused, not shared): [bottle] at ~10 Hz, [tip] on
 * every frame with the last bottle box.
 */
class TipChain(
    private val spec: TipSpec,
    private val sise: ModelRun?,
    private val uc: ModelRun?,
    /** sise's input size (from the model's input shape [1, 3, H, W]); 640 x 640 for the frozen sise. */
    val siseW: Int = TipSpec.SISE_SIZE,
    val siseH: Int = siseW,
) {
    private var letterbox: Letterbox? = null
    private val siseIn = FloatArray(3 * siseW * siseH)
    private val ucIn = FloatArray(3 * spec.cropSize * spec.cropSize)
    private val cropper = Cropper(spec.pad)

    /** Prep and model time of the last call, ms. */
    var prepMs = 0.0
        private set
    var runMs = 0.0
        private set

    fun letterboxFor(w: Int, h: Int): Letterbox =
        letterbox?.takeIf { it.frameW == w && it.frameH == h } ?: Letterbox(w, h, siseW, siseH).also { letterbox = it }

    /** The bottle box in frame pixels, or null when sise's best score is under the threshold. */
    fun bottle(img: RgbaImage): Box? {
        val lb = letterboxFor(img.width, img.height)
        val t0 = System.nanoTime()
        lb.fill(img, siseIn, spec.pad)
        val t1 = System.nanoTime()
        val out = sise!!.run(siseIn)
        runMs = (System.nanoTime() - t1) / 1e6
        prepMs = (t1 - t0) / 1e6
        return bottleFromRaw(out, lb)
    }

    fun bottleFromRaw(out: FloatArray, lb: Letterbox): Box? =
        Yolo.detect(out, out.size / 5, spec.siseScoreMin)?.let { lb.toFrame(it) }

    /** The tip in frame pixels for [bottle] (frame pixels), or null when uc's best score is under the threshold. */
    fun tip(img: RgbaImage, bottle: Box): Tip? {
        val g = CropGeom.of(bottle, spec.cropMargin, spec.cropSize)
        val t0 = System.nanoTime()
        cropper.fill(img, g, ucIn)
        val t1 = System.nanoTime()
        val out = uc!!.run(ucIn)
        runMs = (System.nanoTime() - t1) / 1e6
        prepMs = (t1 - t0) / 1e6
        return tipFromRaw(out, g)
    }

    /** Box corners clipped to the crop, then back to the frame with the crop's first k, tx, ty. */
    fun tipFromRaw(out: FloatArray, g: CropGeom): Tip? {
        val d = Yolo.detect(out, out.size / 5, spec.ucScoreMin) ?: return null
        val s = spec.cropSize.toDouble()
        val (x1, y1) = g.toFrame(d.x1.coerceIn(0.0, s), d.y1.coerceIn(0.0, s))
        val (x2, y2) = g.toFrame(d.x2.coerceIn(0.0, s), d.y2.coerceIn(0.0, s))
        return Tip(Box(x1, y1, x2, y2, d.score, "tip"))
    }

    /** sise input of an already letterboxed siseW x siseH image (reference test 7). */
    fun siseOnInput(img: RgbaImage): FloatArray = sise!!.run(planar(img, siseIn))

    /** uc on an already cropped 320 image (reference test 7). */
    fun ucOnInput(img: RgbaImage): FloatArray = uc!!.run(planar(img, ucIn))

    companion object {
        /** RGBA -> NCHW RGB / 255. */
        fun planar(img: RgbaImage, out: FloatArray): FloatArray {
            val plane = img.width * img.height
            require(out.size == 3 * plane)
            for (y in 0 until img.height) for (x in 0 until img.width) {
                val i = y * img.width + x
                for (c in 0 until 3) out[c * plane + i] = img.at(x, y, c) / 255f
            }
            return out
        }
    }
}

/**
 * The last bottle box from sise, used by uc for at most [maxAgeMs] after the
 * frame it was found in (ANDROID.md section 7). Ages are capture-time
 * differences, never arrival times; a newer "no bottle" drops the box at
 * once; a late result for an older frame never replaces a newer one.
 */
class BoxHolder(private val maxAgeMs: Long) {
    private var box: Box? = null
    private var frameMs = Long.MIN_VALUE

    @Synchronized
    fun onSise(captureMs: Long, b: Box?) {
        if (captureMs >= frameMs) {
            frameMs = captureMs
            box = b
        }
    }

    /** The box for a frame captured at [nowCaptureMs], or null. */
    @Synchronized
    fun get(nowCaptureMs: Long): Box? = box?.takeIf { nowCaptureMs - frameMs in 0..maxAgeMs }

    /** sise's newest result: its frame (ms) and whether it found a bottle; null before the first. */
    @Synchronized
    fun newest(): Pair<Long, Boolean>? = if (frameMs == Long.MIN_VALUE) null else frameMs to (box != null)

    /** [get] with the capture time of the box's frame, ms. */
    @Synchronized
    fun getWithFrame(nowCaptureMs: Long): Pair<Box, Long>? = get(nowCaptureMs)?.let { it to frameMs }
}

/**
 * Decides by frame timestamps (not frame counts) whether a worker running at
 * about [hz] is due for the frame at tNs: due when one period has passed since
 * the last frame it took, less half a frame interval of slack, so the rate is
 * the same at 30, 60 or 120 fps.
 */
class RateGate(hz: Double) {
    private val periodNs = (1e9 / hz).toLong()
    private var lastTakenNs = Long.MIN_VALUE
    private var lastFrameNs = Long.MIN_VALUE
    private var frameDtNs = 0.0

    /** Call once per frame in time order; true when due ([take] it if the worker is free). */
    fun due(tNs: Long): Boolean {
        if (lastFrameNs != Long.MIN_VALUE) {
            val dt = (tNs - lastFrameNs).toDouble()
            frameDtNs = if (frameDtNs == 0.0) dt else 0.9 * frameDtNs + 0.1 * dt
        }
        lastFrameNs = tNs
        return lastTakenNs == Long.MIN_VALUE || tNs - lastTakenNs >= periodNs - frameDtNs / 2
    }

    fun take(tNs: Long) {
        lastTakenNs = tNs
    }
}

/**
 * Recent tip results by capture time, for pairing a tip with the face of the
 * same moment. A result is "no tip" when [Entry.tip] is null.
 */
class TipTrack(private val capacity: Int = 32) {
    data class Entry(val tNs: Long, val tip: Tip?, val bottle: Box?)

    private val items = ArrayDeque<Entry>()

    @Synchronized
    fun add(e: Entry) {
        // keep time order; a late older result goes in its place
        var i = items.size
        while (i > 0 && items[i - 1].tNs > e.tNs) i--
        items.add(i, e)
        while (items.size > capacity) items.removeFirst()
    }

    /** The newest result. */
    @Synchronized
    fun latest(): Entry? = items.lastOrNull()

    /**
     * The result whose frame is nearest to [tNs] (the newer one on a tie), if
     * within [maxSkewNs]; null otherwise, so a tip is never paired with a face
     * from another moment.
     */
    @Synchronized
    fun nearest(tNs: Long, maxSkewNs: Long): Entry? {
        var best: Entry? = null
        var bestD = Long.MAX_VALUE
        for (e in items) {
            val d = kotlin.math.abs(e.tNs - tNs)
            if (d <= bestD) {
                best = e
                bestD = d
            }
        }
        return best?.takeIf { bestD <= maxSkewNs }
    }
}
