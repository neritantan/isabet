package org.isabet.app.camera

import android.content.Context
import com.mindspore.MSTensor
import com.mindspore.Model
import com.mindspore.config.CpuBindMode
import com.mindspore.config.DeviceType
import com.mindspore.config.MSContext
import com.mindspore.config.ModelType
import org.isabet.core.tip.ModelRun
import java.io.FileInputStream
import java.nio.channels.FileChannel
import java.security.MessageDigest

/**
 * A MindSpore Lite model (.ms) from the APK's assets, float32 on the CPU by
 * default (ANDROID.md section 8: FP16, GPU and NPU may change the results and
 * are experiments until the same reference tests pass with them, see
 * docs/notes/android-real-tip.md). Not thread-safe: create and run it on one thread.
 */
class MsModel private constructor(
    val name: String,
    private val model: Model,
    private val context: MSContext,
    val inputShape: IntArray,
) : ModelRun, AutoCloseable {
    private val input: MSTensor = model.inputs[0]
    private val output: MSTensor = model.outputs[0]

    override fun run(input: FloatArray): FloatArray {
        check(this.input.setData(input)) { "$name: setData failed" }
        check(model.predict()) { "$name: predict failed" }
        return output.floatData
    }

    override fun close() {
        model.free()
        context.free()
    }

    /** How the CPU threads are bound (MindSpore CpuBindMode). */
    enum class Bind(val mode: Int) { NONE(CpuBindMode.NO_BIND), HIGH(CpuBindMode.HIGHER_CPU), MID(CpuBindMode.MID_CPU) }

    /**
     * Where the model runs. GPU: MindSpore's OpenCL GPU first, the CPU for any
     * op the GPU lacks. GPU_ONLY: no CPU device, so such an op makes the build
     * fail instead of falling back silently (to check that a model runs whole
     * on the GPU).
     */
    enum class Device { CPU, GPU, GPU_ONLY }

    companion object {
        /**
         * Loads [asset] (memory-mapped; the APK keeps .ms uncompressed) after
         * checking its sha256 against [sha256], and checks the input is
         * [1, 3, [side], [side]], or with [side] null any [1, 3, H, W] (sise:
         * the size is read from the model, [inputShape]).
         */
        fun fromAsset(
            ctx: Context, asset: String, sha256: String, side: Int?, threads: Int, bind: Bind,
            /** FP16 arithmetic (experiment, off by default). */
            fp16: Boolean = false,
            device: Device = Device.CPU,
            /** CPU cores for the model's threads (MindSpore setThreadAffinity); null: [bind] decides. */
            cores: List<Int>? = null,
        ): MsModel {
            val got = ctx.assets.open(asset).use { s ->
                val md = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
                md.digest().joinToString("") { "%02x".format(it) }
            }
            check(got == sha256) { "$asset: sha256 $got, FROZEN.json says $sha256" }
            val fd = ctx.assets.openFd(asset)
            val map = FileInputStream(fd.fileDescriptor).channel.use {
                it.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
            }
            fd.close()
            val c = MSContext()
            check(c.init(threads, bind.mode)) { "$asset: MSContext.init failed" }
            if (cores != null) c.setThreadAffinity(ArrayList(cores))
            if (device != Device.CPU) check(c.addDeviceInfo(DeviceType.DT_GPU, fp16, 0)) { "$asset: GPU device failed" }
            if (device != Device.GPU_ONLY) check(c.addDeviceInfo(DeviceType.DT_CPU, fp16, 0)) { "$asset: CPU device failed" }
            val m = Model()
            if (!m.build(map, ModelType.MT_MINDIR, c)) {
                c.free()
                error("$asset: the model did not build")
            }
            val shape = m.inputs[0].shape
            if (side != null) {
                check(shape.contentEquals(intArrayOf(1, 3, side, side))) { "$asset: input ${shape.contentToString()}, want [1, 3, $side, $side]" }
            } else {
                check(shape.size == 4 && shape[0] == 1 && shape[1] == 3 && shape[2] > 0 && shape[3] > 0) {
                    "$asset: input ${shape.contentToString()}, want [1, 3, H, W]"
                }
            }
            return MsModel(asset, m, c, shape)
        }
    }
}
