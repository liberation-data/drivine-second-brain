package dev.drivine.secondbrain.app

import dev.drivine.secondbrain.Document
import dev.drivine.secondbrain.Fact
import dev.drivine.secondbrain.Retrieval
import org.liberationdata.fornax.llama.LlamaModel

/** A note the answer may cite, numbered as the model saw it: `[1]` in the answer is `sources[0]`. */
data class Source(val n: Int, val id: String, val title: String)

/** The notes an answer may cite, numbered: full-text's ranking first, then any other note a fact rests on, an inference's before the rest. */
fun sourcesOf(found: Retrieval, notes: Map<String, Document>): List<Source> {
    val ordered = (found.notes.map { it.document } + (found.inferred.flatMap { it.because } + found.facts).flatMap { it.sources.orEmpty() }.mapNotNull { notes[it] })
        .distinctBy { it.id }
    return ordered.mapIndexed { k, d -> Source(k + 1, d.id, d.title) }
}

// The model has 8192 tokens of context, for the prompt and the answer, and a prompt over it is refused. These keep
// the prompt inside it at two characters a token, worse than English prose or Markdown does.
private const val MAX_FACT_CHARS = 3_000
private const val MAX_NOTE_CHARS = 8_000
private const val MAX_TITLE_CHARS = 120

/**
 * The prompt: the question, the facts and the notes, numbered as [sources] numbers them. What doesn't fit the model's
 * context is cut: facts (and those behind an inference) past the first few thousand characters, sources after the first twenty, and the end of a long
 * note (the notes share the room evenly).
 */
internal fun promptFor(question: String, found: Retrieval, sources: List<Source>, notes: Map<String, Document>): String {
    val shown = sources.take(20)
    val number = shown.associate { it.id to it.n }
    fun List<String>.within(chars: Int): List<String> {
        var room = chars
        return filter { line -> (line.length + 2 <= room).also { if (it) room -= line.length + 2 } }
    }
    fun stated(f: Fact) = "${f.from} ${f.rel} ${f.to} ${f.sources.orEmpty().mapNotNull { number[it] }.joinToString("") { "[$it]" }}".trimEnd()
    val inferred = found.inferred.map { i ->
        "- ${i.from} ${i.rel} ${i.to} (inferred: ${i.because.map(::stated).within(MAX_FACT_CHARS / 2).joinToString("; ")})"
    }
    val facts = (inferred + found.facts.map { "- ${stated(it)}" }).within(MAX_FACT_CHARS).joinToString("\n")
    val share = MAX_NOTE_CHARS / shown.size.coerceAtLeast(1)
    val excerpts = shown.joinToString("\n\n") { s ->
        val text = notes.getValue(s.id).text.trim()
        "[${s.n}] ${s.title.take(MAX_TITLE_CHARS)}\n${if (text.length > share) text.take(share) + "…" else text}"
    }
    // Joined, not trimIndent: that would measure the notes' own indentation and leave or strip the wrong amount.
    return listOf(
        "Question: $question",
        "Facts from the knowledge graph (each cites the notes it comes from):\n${facts.ifBlank { "(none)" }}",
        "Notes:\n${excerpts.ifBlank { "(none)" }}",
    ).joinToString("\n\n")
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
        val prompt = promptFor(question, found, sources, notes)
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
            answer the question, say so in one sentence. Answer in one or two short sentences. Report who did what in the
            notes' own words: owning a rollout is not developing or making the thing. Call people by name. After each claim,
            cite the notes it comes from by number, like [1] or [1][2]. Never cite a number you were not given.
        """.trimIndent().replace("\n", " ")
    }
}
