package dev.drivine.secondbrain.app

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.drivine.secondbrain.DemoModel
import dev.drivine.secondbrain.Document
import dev.drivine.secondbrain.Embedder
import dev.drivine.secondbrain.Fornax4jEmbedder
import dev.drivine.secondbrain.LexicalEmbedder
import dev.drivine.secondbrain.Retrieval
import dev.drivine.secondbrain.RuleExtractor
import dev.drivine.secondbrain.SecondBrain
import dev.drivine.secondbrain.requireModels
import org.drivine.Drivine
import org.drivine.connection.ConnectionProperties
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseType
import org.liberationdata.fornax.llama.LlamaModel
import java.awt.Desktop
import java.net.BindException
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import kotlin.io.path.deleteIfExists
import kotlin.system.exitProcess

/**
 * The second brain as an app: `./gradlew app` builds the brain from `docs/` (the same six steps as `runFornax`, with
 * real embeddings), loads a local model to write answers, and serves the page on http://127.0.0.1:5193.
 *
 * Without a browser: `./gradlew app --args="--ask 'Who leads Beacon?'"` prints what retrieval found and the answer.
 * Add `--no-llm` to see retrieval alone (no 2.5 GB model), and `-Dapp.lexical=true` to use the dependency-free
 * embedder too: then it needs no model at all. `--no-open` doesn't open the browser.
 */
fun main(args: Array<String>) {
    val lexical = System.getProperty("app.lexical") == "true"
    val noLlm = "--no-llm" in args
    val question = args.indexOf("--ask").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }
    val port = System.getProperty("app.port")?.toInt() ?: 5193
    val dbFile = Path.of("brain.db")
    requireModels(*listOfNotNull(DemoModel.EMBEDDING.takeUnless { lexical }, DemoModel.ANSWERS.takeUnless { noLlm }).toTypedArray())
    // Taken before brain.db is touched: an app that is already open keeps its file.
    val server = if (question != null) null else try {
        HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
    } catch (e: BindException) {
        System.err.println("Port $port is in use. If the app is already open, use that one: both would write brain.db. If not, -Dapp.port=5194 opens it on another port.")
        exitProcess(1)
    }
    listOf("", "-wal", "-shm").forEach { Path.of("$dbFile$it").deleteIfExists() }

    println("Building a second brain in one file: ${dbFile.toAbsolutePath()}\n")
    val embedder: Embedder = if (lexical) LexicalEmbedder() else Fornax4jEmbedder()
    val drivine = Drivine(DataSourceMap(mapOf("brain" to ConnectionProperties(type = DatabaseType.SQLITE, databaseName = dbFile.toString()))))
    val brain = SecondBrain(drivine, "brain", embedder, RuleExtractor(), resolveThreshold = if (lexical) 0.70 else 0.90)
    val docs = brain.ingestDocuments(Path.of("docs"))
    val extractions = brain.extractEntities(docs)
    brain.buildGraph(extractions, brain.resolveEntities(extractions))
    val notes = docs.associateBy { it.id }
    // The same notes with the duplicate left in, so the page can show what resolving it is worth. Only the page asks it.
    val unresolved = if (server == null) null else unresolvedBrain(embedder, docs)

    val answerer = if (noLlm) null else {
        println("\nLoading the answer model (Qwen3 4B Instruct, on this machine)…")
        Answerer(LlamaModel(DemoModel.ANSWERS.weights, LlamaModel.Mode.CHAT))
    }

    if (question != null) {
        val found = brain.retrieve(question)
        val sources = sourcesOf(found, notes)
        println("\nQ: $question")
        println("  seeds (${found.seededBy}): ${found.seeds.joinToString { it.name.orEmpty() }}")
        found.notes.forEach { println("  note: ${it.document.title} (BM25 ${"%.3f".format(it.score)})") }
        found.inferred.forEach { i -> println("  inferred: ${i.from} ${i.rel} ${i.to}, because ${i.because.joinToString { "${it.from} ${it.rel} ${it.to}" }}") }
        found.facts.forEach { println("  fact: ${it.from} ${it.rel} ${it.to}  ${it.sources.orEmpty().mapNotNull { id -> notes[id]?.title }}") }
        sources.forEach { println("  [${it.n}] ${it.title}") }
        if (answerer != null) {
            print("\nA: ")
            answerer.answer(question, found, sources, notes) { print(it); System.out.flush() }
            println()
        }
        answerer?.close(); drivine.close(); (embedder as? AutoCloseable)?.close()
        return
    }

    server!!
    serve(server, brain, unresolved!!, docs, answerer?.let { a -> { q, found, sources, onToken -> a.answer(q, found, sources, notes, onToken) } })
    val url = "http://127.0.0.1:$port/"
    println("\nSecond brain is open at $url (Ctrl+C to stop)")
    if ("--no-open" !in args) runCatching { if (Desktop.isDesktopSupported()) Desktop.getDesktop().browse(URI(url)) }
    Runtime.getRuntime().addShutdownHook(Thread { server.stop(0); answerer?.close(); drivine.close(); (embedder as? AutoCloseable)?.close() })
}

/**
 * A second brain of the same notes whose duplicates are never resolved, in a file of its own that goes when the app
 * does, however it ends: the answer model is still to load, and may fail to, or be stopped by a Ctrl+C.
 */
private fun unresolvedBrain(embedder: Embedder, docs: List<Document>): SecondBrain {
    val dir = Files.createTempDirectory("second-brain")
    val drivine = Drivine(DataSourceMap(mapOf("brain" to ConnectionProperties(type = DatabaseType.SQLITE, databaseName = dir.resolve("unresolved.db").toString()))))
    Runtime.getRuntime().addShutdownHook(Thread { drivine.close(); dir.toFile().deleteRecursively() })
    val brain = SecondBrain(drivine, "brain", embedder, RuleExtractor(), resolveThreshold = Double.POSITIVE_INFINITY, say = {})
    brain.ingestDocuments(Path.of("docs"))
    val extractions = brain.extractEntities(docs)
    brain.buildGraph(extractions, brain.resolveEntities(extractions))
    return brain
}

/** Writes an answer to a question from what retrieval found, streaming it as it goes: [Answerer], but in tests. */
internal typealias Answers = (question: String, found: Retrieval, sources: List<Source>, onToken: (String) -> Unit) -> String

/**
 * Starts [server] on the page and its API. Without [answers], a question gets what retrieval found and no answer.
 * [unresolved] answers instead of [brain] when the page has the merge switched off.
 */
internal fun serve(server: HttpServer, brain: SecondBrain, unresolved: SecondBrain, docs: List<Document>, answers: Answers?) {
    val notes = docs.associateBy { it.id }
    // Platform threads: SQLite's native calls, and the wait for the model, pin a virtual thread's carrier on JDK 22 and
    // 23, so a few questions at once would stall the page.
    server.executor = Executors.newCachedThreadPool()
    server.route("/api/notes", "GET") { ex -> ex.json(notesPayload(brain, docs, answers != null)) }
    server.route("/api/graph", "GET") { ex -> ex.json(mapOf("resolved" to brain.graph(), "unresolved" to unresolved.graph())) }
    server.route("/api/ask", "POST") { ex -> ask(ex, brain, unresolved, answers, notes) }
    server.route("/", "GET") { ex -> serveStatic(ex) }
    server.start()
}

/**
 * Listening on 127.0.0.1 doesn't keep other web pages out: a site whose name is made to resolve to 127.0.0.1 is
 * same-origin with this server, and could read the notes. Its requests still carry its own name as Host, so only this
 * machine's names are answered.
 */
private fun HttpServer.route(path: String, method: String, handle: (HttpExchange) -> Unit) {
    createContext(path) { ex ->
        val host = ex.requestHeaders.getFirst("Host")?.substringBefore(':')?.lowercase()
        when {
            host != "127.0.0.1" && host != "localhost" -> ex.status(403)
            ex.requestMethod != method -> ex.status(405)
            else -> handle(ex)
        }
    }
}

// A null "resolved" is refused, where Jackson would read it as false and answer from the other brain.
private val mapper = jacksonObjectMapper().enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)

private fun notesPayload(brain: SecondBrain, docs: List<Document>, answers: Boolean) = mapOf(
    "answers" to answers,
    "notes" to docs.map { d ->
        mapOf("id" to d.id, "title" to d.title, "text" to d.text, "entities" to brain.entitiesIn(d.id).map { mapOf("id" to it.id, "name" to it.name, "kind" to it.kind) })
    },
)

private data class AskRequest(val question: String = "", val resolved: Boolean = true)

/** A question in, server-sent events out: `found` (what retrieval found), `token`s of the answer, then `done`. */
private fun ask(ex: HttpExchange, brain: SecondBrain, unresolved: SecondBrain, answers: Answers?, notes: Map<String, Document>) {
    // A page on another site can post a form here, but not JSON: that needs a preflight, which gets no permission.
    val type = ex.requestHeaders.getFirst("Content-Type")?.substringBefore(';')?.trim()
    if (!type.equals("application/json", ignoreCase = true)) return ex.status(415)
    val request = runCatching { mapper.readValue<AskRequest>(ex.requestBody) }.getOrNull()
    val question = request?.question?.trim().orEmpty()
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
            val found: Retrieval = (if (request!!.resolved) brain else unresolved).retrieve(question)
            val sources = sourcesOf(found, notes)
            send("found", mapOf(
                "seeds" to found.seeds, "seededBy" to found.seededBy, "facts" to found.facts, "inferred" to found.inferred, "sources" to sources,
                "notes" to found.notes.map { mapOf("id" to it.document.id, "title" to it.document.title, "score" to it.score) },
            ))
            if (answers == null) return@use send("done", mapOf("answer" to null))
            val answer = answers(question, found, sources) { send("token", it) }
            send("done", mapOf("answer" to answer))
        } catch (e: Exception) {
            send("error", mapOf("message" to (e.message ?: e.javaClass.simpleName)))
        }
    }
}

private fun serveStatic(ex: HttpExchange) {
    val path = ex.requestURI.path.let { if (it == "/") "/index.html" else it }
    // A directory is a resource too, and reads as a listing of what's in it: only files are served.
    if (".." in path || '.' !in path.substringAfterLast('/')) return ex.status(404)
    val bytes = Source::class.java.getResourceAsStream("/web$path")?.use { it.readBytes() } ?: return ex.status(404)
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
