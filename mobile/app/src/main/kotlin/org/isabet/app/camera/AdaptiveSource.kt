package org.isabet.app.camera

import android.util.Log

/**
 * Picks the camera mode at run time: tries [candidates] in order and keeps the
 * first that really delivers, i.e. whose frame timestamps show at least
 * [minShare] of the asked rate over [probeNs] (after [settleNs] from its first
 * frame). One that does not is stopped and the next is tried; the last one is
 * kept whatever it delivers. Frames reach the sink during the probe too.
 *
 * [make] builds the backend for a request (CameraX, Camera2, ...), so MediaPipe
 * and :core never see which one runs.
 */
class AdaptiveSource(
    private val candidates: List<CameraRequest>,
    private val make: (CameraRequest) -> FrameSource,
    private val onChosen: (CameraRequest, Double) -> Unit = { _, _ -> },
    private val settleNs: Long = 500_000_000,
    private val probeNs: Long = 1_000_000_000,
    private val minShare: Double = 0.9,
) : FrameSource {
    init {
        require(candidates.isNotEmpty())
    }

    @Volatile private var current: FrameSource? = null
    @Volatile private var stopped = false
    private var index = 0

    /** The request in use, once chosen (or the one being probed). */
    @Volatile var request: CameraRequest = candidates.first()
        private set

    override fun start(sink: FrameSink) = startAt(0, sink)

    private fun startAt(i: Int, sink: FrameSink) {
        if (stopped) return
        index = i
        val req = candidates[i]
        request = req
        val last = i == candidates.lastIndex
        val src = make(req)
        current = src
        var firstNs = -1L
        var count = 0
        var decided = last
        if (last) onChosen(req, Double.NaN)
        src.start(object : FrameSink {
            override fun onStarted(info: SourceInfo) = sink.onStarted(info)

            override fun onFrame(frame: CameraFrame) {
                if (!decided) {
                    val t = frame.tNs
                    if (firstNs < 0) firstNs = t
                    val since = t - firstNs
                    if (since >= settleNs) count++
                    if (since >= settleNs + probeNs) {
                        decided = true
                        val fps = (count - 1) * 1e9 / (since - settleNs)
                        if (fps >= minShare * req.fps) {
                            Log.i(TAG, "${req.label}: delivers %.1f fps, kept".format(fps))
                            onChosen(req, fps)
                        } else {
                            Log.i(TAG, "${req.label}: delivers %.1f fps < %.0f%% of ${req.fps}, next".format(fps, minShare * 100))
                            frame.release()
                            Thread({
                                src.stop()
                                startAt(i + 1, sink)
                            }, "camera-switch").start()
                            return
                        }
                    }
                }
                sink.onFrame(frame)
            }

            override fun onSourceDrop(tNs: Long) = sink.onSourceDrop(tNs)
            override fun onCapture(stats: CaptureStats) = sink.onCapture(stats)
            override fun onAux(tNs: Long) = sink.onAux(tNs)

            override fun onError(message: String, e: Throwable?) {
                if (last || stopped) {
                    sink.onError(message, e)
                    return
                }
                Log.w(TAG, "${req.label} failed ($message), next")
                decided = true
                Thread({
                    src.stop()
                    startAt(i + 1, sink)
                }, "camera-switch").start()
            }
        })
    }

    override fun stop() {
        stopped = true
        current?.stop()
    }

    companion object {
        const val TAG = "IsabetCamPick"
    }
}
