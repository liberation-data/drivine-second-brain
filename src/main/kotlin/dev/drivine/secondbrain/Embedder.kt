package dev.drivine.secondbrain

import kotlin.math.sqrt

/**
 * Turns text into a vector. The whole demo talks to this interface, never to a concrete model,
 * so you can drop in a real embedding model or API (sentence-transformers via DJL/ONNX, Voyage,
 * OpenAI, Cohere, …) by implementing one method — nothing else in the pipeline changes.
 */
fun interface Embedder {
    fun embed(text: String): List<Float>
}

/**
 * A small, dependency-free lexical embedder so this demo runs with zero setup and is fully
 * reproducible offline. It hashes L2-normalized character trigrams into a fixed-width vector.
 *
 * It is genuinely lexical, not hand-rigged: "Sensor-X" and "Sensor X" land close together
 * because they share almost all their trigrams, while unrelated names stay far apart. That is
 * what lets the resolve step catch the duplicate using real vector search — not a lookup table.
 *
 * It is NOT semantic: it keys off characters, not meaning. For open-domain text, swap in a real
 * embedding model (see [Embedder]). The rest of the pipeline is identical either way.
 */
class LexicalEmbedder(private val dim: Int = 256) : Embedder {
    override fun embed(text: String): List<Float> {
        val v = FloatArray(dim)
        val norm = " " + text.lowercase().trim() + " "
        if (norm.length >= 3) {
            for (i in 0..norm.length - 3) {
                val tri = norm.substring(i, i + 3)
                val bucket = (tri.hashCode() and 0x7fffffff) % dim
                v[bucket] += 1f
            }
        }
        var mag = 0.0
        for (x in v) mag += (x * x).toDouble()
        mag = sqrt(mag)
        if (mag == 0.0) return v.toList()
        return v.map { (it / mag).toFloat() }
    }
}
