package dev.drivine.secondbrain.app

import com.sun.net.httpserver.HttpServer
import dev.drivine.secondbrain.DemoModel
import dev.drivine.secondbrain.Document
import dev.drivine.secondbrain.EntityRef
import dev.drivine.secondbrain.Fact
import dev.drivine.secondbrain.FoundNote
import dev.drivine.secondbrain.Inferred
import dev.drivine.secondbrain.LexicalEmbedder
import dev.drivine.secondbrain.Retrieval
import dev.drivine.secondbrain.RuleExtractor
import dev.drivine.secondbrain.SecondBrain
import dev.drivine.secondbrain.howToGet
import org.drivine.Drivine
import org.drivine.connection.ConnectionProperties
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseType
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourcesTest {
    private val a = Document("a.md", "Standup", "Ada")
    private val b = Document("b.md", "Standup", "Ravi")
    private val notes = listOf(a, b).associateBy { it.id }

    private fun found(notes: List<Document>, vararg sources: List<String>?) =
        Retrieval(notes.map { FoundNote(it, 1.0) }, listOf(EntityRef("x", "X", "Thing")), "named in the question", sources.map { Fact("X", "R", "Y", it) })

    @Test
    fun `full-text's notes come first, then the facts', each once`() {
        assertEquals(listOf(Source(1, "b.md", "Standup"), Source(2, "a.md", "Standup")), sourcesOf(found(listOf(b), listOf("a.md", "b.md"), null), notes))
    }

    @Test
    fun `a fact cites its own note when two share a title`() {
        val found = found(listOf(a, b), listOf("a.md"), listOf("b.md"))
        val prompt = promptFor("Q", found, sourcesOf(found, notes), notes)
        assertContains(prompt, "- X R Y [1]\n- X R Y [2]")
    }

    @Test
    fun `nothing found still makes a prompt`() {
        assertContains(promptFor("Q", found(emptyList()), emptyList(), notes), "(none)\n\nNotes:\n(none)")
    }

    @Test
    fun `the prompt is not indented`() {
        val found = found(listOf(a), listOf("a.md"), listOf("a.md"))
        assertTrue(promptFor("Q", found, sourcesOf(found, notes), notes).lines().none { it.startsWith(" ") })
    }

    @Test
    fun `the prompt stays inside the model's context however much was found`() {
        val docs = (1..60).map { Document("$it.md", "T".repeat(5000), "word ".repeat(5000)) }
        val found = found(docs, *Array(2000) { listOf("${it % 20 + 1}.md") })
        val all = docs.associateBy { it.id }
        // 8192 tokens, less 300 for the answer and 250 for the system prompt and the chat template, at two characters each.
        val prompt = promptFor("Q".repeat(500), found, sourcesOf(found, all), all)
        assertTrue(prompt.length <= (8192 - 300 - 250) * 2, "${prompt.length}")
    }

    private val depends = Fact("Beacon", "REUSES", "Sensor-X", listOf("b.md"))

    private fun inferring(found: Retrieval, vararg because: Fact) =
        found.copy(inferred = listOf(Inferred("Beacon", "DEPENDS_ON_WORK_OF", "Ada", because.toList())), facts = found.facts + because)

    @Test
    fun `an inference is in the prompt first, with the facts behind it and their notes`() {
        val found = inferring(found(listOf(a, b), listOf("a.md")), depends)
        assertContains(
            promptFor("Q", found, sourcesOf(found, notes), notes),
            "):\n- Beacon DEPENDS_ON_WORK_OF Ada (inferred: Beacon REUSES Sensor-X [2])\n- X R Y [1]\n- Beacon REUSES Sensor-X [2]",
        )
    }

    @Test
    fun `an inference with more behind it than fits is still in the prompt, and so are the facts`() {
        val found = inferring(found(listOf(a, b), listOf("a.md")), *Array(400) { depends.copy(to = "Tool $it") })
        val prompt = promptFor("Q", found, sourcesOf(found, notes), notes)
        assertContains(prompt, "- Beacon DEPENDS_ON_WORK_OF Ada (inferred: Beacon REUSES Tool 0 [2]; ")
        assertContains(prompt, "\n- X R Y [1]")
    }

    @Test
    fun `a fact too long for the prompt doesn't take the ones after it along`() {
        val found = found(listOf(a, b), listOf("a.md")).let { it.copy(facts = listOf(depends.copy(to = "T".repeat(5000))) + it.facts) }
        assertContains(promptFor("Q", found, sourcesOf(found, notes), notes), "- X R Y [1]")
    }

    @Test
    fun `the notes an inference rests on are among those the prompt has room for`() {
        val docs = (1..40).map { Document("$it.md", "Note $it", "text") }
        val all = docs.associateBy { it.id } + notes
        val found = inferring(found(docs.take(3), *Array(40) { listOf("${it + 1}.md") }), depends)
        assertContains(promptFor("Q", found, sourcesOf(found, all), all), "(inferred: Beacon REUSES Sensor-X [4])")
    }
}

class ModelsTest {
    @Test
    fun `with every model here there is nothing to say`() = assertEquals(null, howToGet(emptyList()))

    @Test
    fun `only the missing models are asked for, with fornax and with JBang`() {
        val message = howToGet(listOf(DemoModel.ANSWERS))!!
        assertContains(message, "\n    fornax pull qwen3-4b ")
        assertContains(message, "\n    jbang fornax@liberation-data/fornax pull qwen3-4b ")
        assertFalse("Embedding" in message)
        val both = howToGet(DemoModel.entries)!!
        DemoModel.entries.forEach { assertContains(both, "\n    fornax pull ${it.reference} ") }
    }

    @Test
    fun `the embedder pulled is the one that is loaded`() {
        val (repo, quant) = DemoModel.EMBEDDING.reference.split(':')
        assertEquals(repo, DemoModel.EMBEDDING.weights.repo)
        assertContains(DemoModel.EMBEDDING.weights.modelFile, quant)
    }
}

class ServerTest {
    @TempDir lateinit var dir: Path

    private fun <T> brain(file: String, threshold: Double, use: (SecondBrain, List<Document>) -> T): T {
        val props = ConnectionProperties(type = DatabaseType.SQLITE, databaseName = dir.resolve(file).toString())
        return Drivine(DataSourceMap(mapOf("brain" to props))).use { drivine ->
            val brain = SecondBrain(drivine, "brain", LexicalEmbedder(), RuleExtractor(), threshold)
            val docs = brain.ingestDocuments(Path.of("docs"))
            val extractions = brain.extractEntities(docs)
            brain.buildGraph(extractions, brain.resolveEntities(extractions))
            use(brain, docs)
        }
    }

    /** Serves the sample notes on a free port, with [answers] in the model's place, and runs [use] with the port. */
    private fun serving(answers: Answers?, use: (Int) -> Unit) = brain("t.db", 0.70) { brain, docs ->
        brain("unresolved.db", Double.POSITIVE_INFINITY) { unresolved, _ ->
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            serve(server, brain, unresolved, docs, answers)
            try { use(server.address.port) } finally { server.stop(0); (server.executor as ExecutorService).shutdownNow() }
        }
    }

    private val echo: Answers = { q, _, _, onToken -> onToken("you asked "); onToken(q); "you asked $q" }

    /** Over a plain socket, since java.net.http won't send another Host. */
    private fun send(port: Int, method: String, path: String, body: String = "", host: String = "127.0.0.1:$port", type: String = "application/json") =
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 20_000
            val bytes = body.toByteArray()
            s.getOutputStream().write("$method $path HTTP/1.1\r\nHost: $host\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes)
            s.getInputStream().readBytes().decodeToString()
        }

    private fun status(response: String) = response.split(' ')[1].toInt()

    private fun ask(port: Int, question: String) = send(port, "POST", "/api/ask", """{"question":"$question"}""")

    @Test
    fun `an answer streams, and ends with done`() = serving(echo) { port ->
        val r = ask(port, "Who leads Beacon?")
        assertEquals(200, status(r))
        val events = Regex("event: (\\w+)").findAll(r).map { it.groupValues[1] }.toList()
        assertEquals(listOf("found", "token", "token", "done"), events)
        assertContains(r, """"seededBy":"named in the question"""")
    }

    @Test
    fun `without a model, what was found and no answer`() = serving(null) { port ->
        assertContains(ask(port, "Beacon"), """data: {"answer":null}""")
        assertContains(send(port, "GET", "/api/notes"), """"answers":false""")
    }

    @Test
    fun `a note's entities have ids, for the page to count two of one name as two`() = serving(null) { port ->
        assertContains(send(port, "GET", "/api/notes"), """{"id":"person:ada","name":"Ada","kind":"Person"}""")
    }

    @Test
    fun `a failing answer is an error event`() = serving({ _, _, _, _ -> error("out of memory") }) { port ->
        assertContains(ask(port, "Beacon"), "event: error\ndata: {\"message\":\"out of memory\"}")
    }

    @Test
    fun `a question of punctuation is answered`() = serving(echo) { port ->
        assertContains(ask(port, "???"), "event: done")
    }

    @Test
    fun `malformed questions are refused`() = serving(echo) { port ->
        listOf("", "null", "[]", "{", "{}", """{"question":null}""", """{"question":"  "}""", """{"question":"${"x".repeat(501)}"}""", """{"question":"Beacon","resolved":null}""", """{"question":"Beacon","resolved":"maybe"}""").forEach {
            assertEquals(400, status(send(port, "POST", "/api/ask", it)), it)
        }
    }

    @Test
    fun `a site whose name resolves here can't read the notes`() = serving(echo) { port ->
        listOf("evil.example:$port", "evil.example", "127.0.0.1.evil.example").forEach { host ->
            listOf("/", "/api/notes").forEach { assertEquals(403, status(send(port, "GET", it, host = host)), "$host $it") }
            assertEquals(403, status(send(port, "POST", "/api/ask", """{"question":"Beacon"}""", host = host)), host)
        }
        assertEquals(200, status(send(port, "GET", "/api/notes", host = "localhost:$port")))
    }

    @Test
    fun `another site's form can't ask, and gets no permission to`() = serving(echo) { port ->
        assertEquals(415, status(send(port, "POST", "/api/ask", """{"question":"Beacon"}""", type = "text/plain")))
        val preflight = send(port, "OPTIONS", "/api/ask")
        assertEquals(405, status(preflight))
        assertFalse(preflight.contains("Access-Control-Allow", ignoreCase = true))
    }

    @Test
    fun `the page is served, its directories and what's around it are not`() = serving(echo) { port ->
        assertContains(send(port, "GET", "/"), "<div id=\"root\">")
        listOf("/assets", "/assets/", "/missing.js", "/../web/index.html", "/%2e%2e/web/index.html").forEach {
            assertEquals(404, status(send(port, "GET", it)), it)
        }
        listOf("/", "/api/notes", "/api/ask").forEach { assertEquals(405, status(send(port, "PUT", it)), it) }
    }

    @Test
    fun `Stop mid-answer stops the model, and the next question is answered`() {
        val stopped = CountDownLatch(1)
        val endless: Answers = { q, _, _, onToken ->
            if (q == "Beacon") try { while (true) { onToken("word ".repeat(100)); Thread.sleep(5) } } finally { stopped.countDown() }
            onToken("fine"); "fine"
        }
        serving(endless) { port ->
            Socket("127.0.0.1", port).use { s ->
                val body = """{"question":"Beacon"}"""
                s.getOutputStream().write("POST /api/ask HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray())
                s.getInputStream().read()
            }
            assertTrue(stopped.await(10, TimeUnit.SECONDS))
            assertContains(ask(port, "Atlas"), "event: done")
        }
    }

    @Test
    fun `questions at once are all answered`() = serving(echo) { port ->
        val pool = Executors.newFixedThreadPool(8)
        val all = (1..40).map { pool.submit<String> { ask(port, "Who leads Beacon $it?") } }.map { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()
        all.forEach { r -> assertContains(r, "event: done"); assertContains(r, "Beacon REUSES Sensor-X".split(' ')[1]) }
    }

    @Test
    fun `with the merge off, the dependency that rests on it is gone`() = serving(echo) { port ->
        val question = "Whose work does Beacon depend on?"
        assertContains(ask(port, question), "\"rel\":\"DEPENDS_ON_WORK_OF\",\"to\":\"Ada\"")
        val off = send(port, "POST", "/api/ask", """{"question":"$question","resolved":false}""")
        assertContains(off, "\"inferred\":[]")
        assertFalse("Ada" in off.substringAfter("event: found").substringBefore("event: token"))
    }

    @Test
    fun `the graph is served with the duplicate merged and without`() = serving(echo) { port ->
        val (resolved, unresolved) = send(port, "GET", "/api/graph").split("\"unresolved\":")
        assertContains(resolved, "Sensor-X"); assertFalse("\"Sensor X\"" in resolved)
        assertContains(unresolved, "\"Sensor-X\""); assertContains(unresolved, "\"Sensor X\"")
    }
}
