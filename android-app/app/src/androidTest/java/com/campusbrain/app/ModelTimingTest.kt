package com.campusbrain.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import java.io.File
import java.nio.LongBuffer

/** How long one run of each model takes, with and without waiting threads that spin. */
class ModelTimingTest {
    private fun say(s: String) { Log.i("STRESS", s) }

    @Test fun oneRunOfEach() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val env = OrtEnvironment.getEnvironment()
        for (asset in listOf("minilm/model.onnx", "reader/line_checker.onnx")) {
            val f = File(app.cacheDir, "t.onnx")
            app.assets.open(asset).use { i -> f.outputStream().use { i.copyTo(it) } }
            for ((threads, spin) in listOf(1 to "0", 2 to "0", 2 to "1")) {
                val t0 = System.nanoTime()
                val s = env.createSession(f.absolutePath, OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(threads)
                    addConfigEntry("session.intra_op.allow_spinning", spin)
                })
                val t1 = System.nanoTime()
                val times = (1..4).map {
                    val n = 48
                    val shape = longArrayOf(1, n.toLong())
                    val feed = listOf("input_ids", "attention_mask", "token_type_ids").associateWith { k ->
                        OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(n) { i -> if (k == "input_ids") 1000L + i else if (k == "attention_mask") 1L else 0L }), shape)
                    }
                    val t = System.nanoTime()
                    s.run(feed).close()
                    (System.nanoTime() - t) / 1_000_000
                }
                say("TIMING $asset threads=$threads spin=$spin load=${(t1 - t0) / 1_000_000} ms runs=$times ms")
                s.close()
            }
        }
    }
}
