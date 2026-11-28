package dev.drivine.secondbrain

import org.liberationdata.fornax.llama.LlamaModel

/**
 * Real, on-device semantic embeddings via [fornax4j](https://fornax4j.org) — the JVM engine that
 * runs GGUF models locally (llama.cpp under the hood). This loads Qwen3-Embedding 0.6B and
 * produces L2-normalized vectors, all on your own machine: no embedding API, no network at query
 * time (the model is fetched once to the Hugging Face cache on first run).
 *
 * It's a drop-in [Embedder] — the entire second-brain pipeline is unchanged; only the vectors get
 * better. Compare `./gradlew run` (the dependency-free lexical embedder) with `./gradlew runFornax`.
 *
 * Needs a Vulkan GPU on Linux / Metal on macOS; pass `-Dfornax.allowCpu=true` to run on the CPU.
 */
class Fornax4jEmbedder : Embedder, AutoCloseable {
    private val model = LlamaModel(LlamaModel.Weights.QWEN3_EMBEDDING_0_6B, LlamaModel.Mode.EMBED)

    override fun embed(text: String): List<Float> = model.embed(text).toList()

    override fun close() = model.close()
}
