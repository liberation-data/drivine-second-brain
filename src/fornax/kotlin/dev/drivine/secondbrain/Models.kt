package dev.drivine.secondbrain

import org.liberationdata.fornax.llama.LlamaModel
import kotlin.system.exitProcess

/**
 * The models this demo runs, and how to get each with the `fornax` command. They are pulled by hand, once, and not by
 * the demo: a few gigabytes shouldn't arrive unasked, and the command is worth knowing.
 */
enum class DemoModel(val weights: LlamaModel.Weights, val reference: String, val size: String) {
    EMBEDDING(LlamaModel.Weights.QWEN3_EMBEDDING_0_6B, "Qwen/Qwen3-Embedding-0.6B-GGUF:Q8_0", "~600 MB"),
    ANSWERS(LlamaModel.Weights.QWEN3_4B, "qwen3-4b", "~2.5 GB"),
}

/** What to do about [missing] models, or null if there are none. */
fun howToGet(missing: List<DemoModel>): String? {
    if (missing.isEmpty()) return null
    fun commands(fornax: String) = missing.joinToString("\n") { "    $fornax pull ${it.reference}   # ${it.size}" }
    return """
        |The models this runs aren't on this machine yet. Get them once, with the fornax command:
        |
        |    curl -fsSL https://fornax4j.org/install.sh | sh
        |${commands("fornax")}
        |
        |or with JBang, which runs Java tools straight from Maven Central (nothing to build, and no Java needed up front):
        |
        |${commands("jbang fornax@liberation-data/fornax")}
        |
        |They go in the Hugging Face cache, where other tools find them too.
    """.trimMargin()
}

/** Stops with how to get them if any of [models] isn't in the cache, before anything is built or deleted. */
fun requireModels(vararg models: DemoModel) {
    val message = howToGet(models.filterNot { it.weights.downloaded() }) ?: return
    System.err.println(message)
    exitProcess(1)
}
