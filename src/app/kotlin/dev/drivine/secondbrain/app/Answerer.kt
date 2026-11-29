package dev.drivine.secondbrain.app

import dev.drivine.secondbrain.Document
import dev.drivine.secondbrain.Retrieval
import org.liberationdata.fornax.llama.LlamaModel

/** A note the answer may cite, numbered as the model saw it: `[1]` in the answer is `sources[0]`. */
data class Source(val n: Int, val id: String, val title: String)

/** The notes an answer may cite, numbered: full-text's ranking first, then any other note a fact rests on. */
fun sourcesOf(found: Retrieval, notes: Map<String, Document>): List<Source> {
    val byTitle = notes.values.associateBy { it.title }
    val ordered = (found.notes.map { it.document } + found.facts.flatMap { it.sources.orEmpty() }.mapNotNull { byTitle[it] })
        .distinctBy { it.id }
    return ordered.mapIndexed { k, d -> Source(k + 1, d.id, d.title) }
}

/**
 * Writes the answer: a local model (Qwen3 4B Instruct, through fornax4j) is given only what [Retrieval] found — the
 * facts from the graph walk and the notes they rest on, numbered — and asked to answer from those alone, citing them.
 * Nothing goes to a hosted model: the weights run on this machine.
 */
class Answerer(private val model: LlamaModel) : AutoCloseable {

    /** Streams the answer to [onToken] as it is written, and returns it whole. One question at a time. */
    @Synchronized
    fun answer(question: String, found: Retrieval, sources: List<Source>, notes: Map<String, Document>, onToken: (String) -> Unit): String {
        val number = sources.associate { it.title to it.n }
        val facts = found.facts.joinToString("\n") { f ->
            val cites = f.sources.orEmpty().mapNotNull { number[it] }.joinToString("") { "[$it]" }
            "- ${f.from} ${f.rel} ${f.to} $cites".trimEnd()
        }
        val excerpts = sources.joinToString("\n\n") { s -> "[${s.n}] ${s.title}\n${notes.getValue(s.id).text.trim()}" }
        val prompt = """
            Question: $question

            Facts from the knowledge graph (each cites the notes it comes from):
            ${facts.ifBlank { "(none)" }}

            Notes:
            $excerpts
        """.trimIndent()
        val result = model.chat(
            listOf(LlamaModel.Message.system(SYSTEM), LlamaModel.Message.user(prompt)),
            LlamaModel.Options.DEFAULT.withTemperature(0.2f).withMaxTokens(300).withSeed(7),
        ) { token -> onToken(token) }
        return result.text()
    }

    override fun close() = model.close()

    private companion object {
        val SYSTEM = """
            You answer questions about a person's notes. Use only the facts and notes you are given: if they don't
            answer the question, say so in one sentence. Answer in one to three short sentences. After each claim,
            cite the notes it comes from by number, like [1] or [1][2]. Never cite a number you were not given.
        """.trimIndent().replace("\n", " ")
    }
}
