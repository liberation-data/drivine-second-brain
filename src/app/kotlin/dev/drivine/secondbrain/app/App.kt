package dev.drivine.secondbrain.app

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.drivine.secondbrain.Document
import dev.drivine.secondbrain.Embedder
import dev.drivine.secondbrain.Fornax4jEmbedder
import dev.drivine.secondbrain.LexicalEmbedder
import dev.drivine.secondbrain.Retrieval
import dev.drivine.secondbrain.RuleExtractor
import dev.drivine.secondbrain.SecondBrain
import org.drivine.Drivine
import org.drivine.connection.ConnectionProperties
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseType
import org.liberationdata.fornax.llama.LlamaModel
import java.awt.Desktop
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import kotlin.io.path.deleteIfExists

/**
 * The second brain as an app: `./gradlew app` builds the brain from `docs/` (the same six steps as `runFornax`, with
 * real embeddings), loads a local model to write answers, and serves the page on http://127.0.0.1:5193.
 *
 * Without a browser: `./gradlew app --args="--ask 'Who leads Beacon?'"` prints what retrieval found and the answer.
 * Add `--no-llm` to see retrieval alone (no 2.5 GB model), and `-Dapp.lexical=true` to use the dependency-free
 * embedder too: then nothing is downloaded at all. `--no-open` doesn't open the browser.
 */
fun main(args: Array<String>) {
    val lexical = System.getProperty("app.lexical") == "true"
    val noLlm = "--no-llm" in args
    val question = args.indexOf("--ask").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }
    val port = System.getProperty("app.port")?.toInt() ?: 5193
    val dbFile = Path.of("brain.db")
    listOf("", "-wal", "-shm").forEach { Path.of("$dbFile$it").deleteIfExists() }

    println("Building a second brain in one file: ${dbFile.toAbsolutePath()}\n")
    val embedder: Embedder = if (lexical) LexicalEmbedder() else Fornax4jEmbedder()
    val drivine = Drivine(DataSourceMap(mapOf("brain" to ConnectionProperties(type = DatabaseType.SQLITE, databaseName = dbFile.toString()))))
    val brain = SecondBrain(drivine, "brain", embedder, RuleExtractor(), resolveThreshold = if (lexical) 0.70 else 0.90)
    val docs = brain.ingestDocuments(Path.of("docs"))
    val extractions = brain.extractEntities(docs)
    brain.buildGraph(extractions, brain.resolveEntities(extractions))
    val notes = docs.associateBy { it.id }

    val answerer = if (noLlm) null else {
        println("\nLoading the answer model (Qwen3 4B Instruct, on this machine; the first run downloads ~2.5 GB)…")
        Answerer(LlamaModel(LlamaModel.Weights.QWEN3_4B, LlamaModel.Mode.CHAT))
    }

    if (question != null) {
        val found = brain.retrieve(question)
        val sources = sourcesOf(found, notes)
        println("\nQ: $question")
        println("  seeds (${found.seededBy}): ${found.seeds.joinToString { it.name.orEmpty() }}")
        found.notes.forEach { println("  note: ${it.document.title} (BM25 ${"%.3f".format(it.score)})") }
        found.facts.forEach { println("  fact: ${it.from} ${it.rel} ${it.to}  ${it.sources.orEmpty()}") }
        sources.forEach { println("  [${it.n}] ${it.title}") }
        if (answerer != null) {
            print("\nA: ")
            answerer.answer(question, found, sources, notes) { print(it); System.out.flush() }
            println()
        }
        answerer?.close(); drivine.close(); (embedder as? AutoCloseable)?.close()
        return
    }

    val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
    server.executor = Executors.newVirtualThreadPerTaskExecutor()
    server.createContext("/api/notes") { ex -> ex.json(notesPayload(brain, docs, answerer != null)) }
    server.createContext("/api/ask") { ex -> ask(ex, brain, answerer, notes) }
    server.createContext("/") { ex -> serveStatic(ex) }
    server.start()
    val url = "http://127.0.0.1:$port/"
    println("\nSecond brain is open at $url (Ctrl+C to stop)")
    if ("--no-open" !in args) runCatching { if (Desktop.isDesktopSupported()) Desktop.getDesktop().browse(URI(url)) }
    Runtime.getRuntime().addShutdownHook(Thread { server.stop(0); answerer?.close(); drivine.close(); (embedder as? AutoCloseable)?.close() })
}

private val mapper = jacksonObjectMapper()

private fun notesPayload(brain: SecondBrain, docs: List<Document>, answers: Boolean) = mapOf(
    "answers" to answers,
    "notes" to docs.map { d ->
        mapOf("id" to d.id, "title" to d.title, "text" to d.text, "entities" to brain.entitiesIn(d.id).map { mapOf("name" to it.name, "kind" to it.kind) })
    },
)

private data class AskRequest(val question: String = "")

/** A question in, server-sent events out: `found` (what retrieval found), `token`s of the answer, then `done`. */
private fun ask(ex: HttpExchange, brain: SecondBrain, answerer: Answerer?, notes: Map<String, Document>) {
    if (ex.requestMethod != "POST") return ex.status(405)
    val question = runCatching { mapper.readValue<AskRequest>(ex.requestBody) }.getOrNull()?.question?.trim().orEmpty()
    if (question.isEmpty() || question.length > 500) return ex.status(400)
    ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
    ex.responseHeaders.add("Cache-Control", "no-cache")
    ex.sendResponseHeaders(200, 0)
    ex.responseBody.use { out ->
        fun send(event: String, data: Any) {
            out.write("event: $event\ndata: ${mapper.writeValueAsString(data)}\n\n".toByteArray())
            out.flush()
        }
        try {
            val found: Retrieval = brain.retrieve(question)
            val sources = sourcesOf(found, notes)
            send("found", mapOf(
                "seeds" to found.seeds, "seededBy" to found.seededBy, "facts" to found.facts, "sources" to sources,
                "notes" to found.notes.map { mapOf("id" to it.document.id, "title" to it.document.title, "score" to it.score) },
            ))
            if (answerer == null) return@use send("done", mapOf("answer" to null))
            val answer = answerer.answer(question, found, sources, notes) { send("token", it) }
            send("done", mapOf("answer" to answer))
        } catch (e: Exception) {
            send("error", mapOf("message" to (e.message ?: e.javaClass.simpleName)))
        }
    }
}

private fun serveStatic(ex: HttpExchange) {
    val path = ex.requestURI.path.let { if (it == "/") "/index.html" else it }
    if (".." in path) return ex.status(404)
    val bytes = Answerer::class.java.getResourceAsStream("/web$path")?.use { it.readBytes() } ?: return ex.status(404)
    val type = when (path.substringAfterLast('.')) {
        "html" -> "text/html; charset=utf-8"
        "js" -> "text/javascript; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "svg" -> "image/svg+xml"
        "woff2" -> "font/woff2"
        else -> Files.probeContentType(Path.of(path)) ?: "application/octet-stream"
    }
    ex.responseHeaders.add("Content-Type", type)
    ex.sendResponseHeaders(200, bytes.size.toLong())
    ex.responseBody.use { it.write(bytes) }
}

private fun HttpExchange.json(data: Any) {
    val bytes = mapper.writeValueAsBytes(data)
    responseHeaders.add("Content-Type", "application/json")
    sendResponseHeaders(200, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}

private fun HttpExchange.status(code: Int) {
    sendResponseHeaders(code, -1)
    close()
}
