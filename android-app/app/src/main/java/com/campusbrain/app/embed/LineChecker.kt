package com.campusbrain.app.embed

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import com.campusbrain.app.data.TAG
import com.campusbrain.app.retrieval.AnswerChecker
import java.io.File
import java.nio.LongBuffer

/**
 * Reads a question and one line of a document together and says how well the
 * line answers it.
 *
 * MiniLM on its own turns the question and the line into two separate vectors,
 * so "Khet 500 is a 5 HP pump" sits right beside "khet 500 weight in kg". This
 * is the same small network, trained further to see both at once, which is what
 * it takes to notice that nobody mentioned a weight. It writes nothing: a
 * number per line is all that comes out. How it was trained is in
 * docs/line-checker.md.
 *
 * Every failure means "no checker", and the reader then goes by the vectors.
 */
class LineChecker private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession,
    private val tokenizer: WordPieceTokenizer,
) : AnswerChecker {

    override fun score(question: String, lines: List<String>): FloatArray? = runCatching {
        val out = FloatArray(lines.size)
        // Like lengths together, so that short lines are not padded to long ones.
        val pairs = lines.map { tokenizer.encodePair(question, it) }
        for (group in pairs.indices.sortedBy { pairs[it].size }.chunked(BATCH)) {
            val width = group.maxOf { pairs[it].size }
            val ids = LongArray(group.size * width)
            val mask = LongArray(ids.size)
            val types = LongArray(ids.size)
            group.forEachIndexed { row, i ->
                val p = pairs[i]
                p.ids.copyInto(ids, row * width)
                p.attentionMask.copyInto(mask, row * width)
                p.typeIds.copyInto(types, row * width)
            }
            val shape = longArrayOf(group.size.toLong(), width.toLong())
            val feed = mapOf(
                "input_ids" to OnnxTensor.createTensor(env, LongBuffer.wrap(ids), shape),
                "attention_mask" to OnnxTensor.createTensor(env, LongBuffer.wrap(mask), shape),
                "token_type_ids" to OnnxTensor.createTensor(env, LongBuffer.wrap(types), shape),
            )
            try {
                session.run(feed).use { result ->
                    @Suppress("UNCHECKED_CAST")
                    val scores = result[0].value as Array<FloatArray>
                    group.forEachIndexed { row, i -> out[i] = scores[row][0] }
                }
            } finally {
                feed.values.forEach { it.close() }
            }
        }
        out
    }.getOrNull()

    companion object {
        private const val ASSET = "reader/line_checker.onnx"
        private const val BATCH = 8

        fun create(context: Context): LineChecker? = try {
            val dir = File(context.filesDir, "reader").apply { mkdirs() }
            val vocab = File(dir, "vocab.txt")
            if (vocab.length() == 0L) copy(context, "minilm/vocab.txt", vocab)
            // Copied out because ONNX Runtime opens a file, and copied again when
            // an update brings a file of another size.
            val model = File(dir, "line_checker.onnx")
            val size = context.assets.open(ASSET).use { it.available().toLong() }
            if (model.length() != size) copy(context, ASSET, model)
            createFrom(model, vocab)
        } catch (e: Throwable) {
            Log.w(TAG, "line checker unavailable: ${e.javaClass.simpleName}: ${e.message}")
            null
        }

        internal fun createFrom(model: File, vocab: File): LineChecker {
            val env = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            return LineChecker(
                env, env.createSession(model.absolutePath, options),
                vocab.inputStream().use { WordPieceTokenizer.fromVocab(it) },
            )
        }

        private fun copy(context: Context, asset: String, to: File) {
            val part = File(to.path + ".part")
            context.assets.open(asset).use { i -> part.outputStream().use { o -> i.copyTo(o) } }
            check(part.renameTo(to)) { "could not store $asset" }
        }
    }
}
