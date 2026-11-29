package dev.drivine.secondbrain

import org.drivine.Drivine
import org.drivine.DrivineException
import org.drivine.connection.ConnectionProperties
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseType
import org.drivine.query.QuerySpecification
import org.drivine.query.transform
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.createDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RetrieveTest {
    @TempDir lateinit var dir: Path

    private fun <T> brain(docs: Path = Path.of("docs"), extractor: Extractor = RuleExtractor(), use: (SecondBrain) -> T): T =
        Drivine(DataSourceMap(mapOf("brain" to ConnectionProperties(type = DatabaseType.SQLITE, databaseName = dir.resolve("t.db").toString())))).use {
            val brain = SecondBrain(it, "brain", LexicalEmbedder(), extractor)
            val extractions = brain.extractEntities(brain.ingestDocuments(docs))
            brain.buildGraph(extractions, brain.resolveEntities(extractions))
            use(brain)
        }

    private fun notes(vararg notes: Pair<String, String>): Path = dir.resolve("notes").createDirectory().also { d ->
        notes.forEach { (name, text) -> d.resolve(name).writeText(text) }
    }

    /** Every name is a Thing, and each thing in a note is linked to the next one there. */
    private fun chain(vararg names: String) = Extractor { doc ->
        val m = names.filter { it in doc.text }.map { Mention("thing:$it", it, "Thing") }
        Extraction(m, m.zipWithNext { a, b -> RelEdge(a.id, "LINKS", b.id) })
    }

    @Test
    fun `an entity is found however the question spells it`() = brain { b ->
        listOf("What does Sensor X support?", "sensor-x?", "Sensor_X", "SENSOR  X").forEach { q ->
            val found = b.retrieve(q)
            assertEquals(listOf("Sensor-X"), found.seeds.map { it.name }, q)
            assertEquals("named in the question", found.seededBy)
        }
    }

    @Test
    fun `a name inside a longer word is not named`() = brain { b ->
        assertEquals(Retrieval(emptyList(), emptyList(), "none", emptyList()), b.retrieve("atlases adage"))
    }

    @Test
    fun `a question naming no entity starts from the top note's`() = brain { b ->
        val found = b.retrieve("read path") // words only that note has: how notes that share a word rank differs between stores
        assertEquals("sensor-research.md", found.notes.first().document.id)
        assertEquals("mentioned in the top note", found.seededBy)
        assertEquals(listOf("Sensor-X"), found.seeds.map { it.name })
    }

    @Test
    fun `facts carry the notes that mention both ends`() = brain { b ->
        val fact = b.retrieve("Atlas").facts.single { it.from == "Atlas" && it.rel == Rel.USES }
        assertEquals(setOf("2026-03-12-atlas-review.md", "atlas-decisions.md"), fact.sources!!.toSet())
    }

    @Test
    fun `the walk goes two hops and no further, and never through a note`() {
        val docs = notes("a.md" to "Alpha Bravo Charlie Delta Echo", "b.md" to "Alpha and Zulu")
        val things = chain("Alpha", "Bravo", "Charlie", "Delta", "Echo")
        brain(docs, things) { b ->
            assertEquals(setOf("Alpha" to "Bravo", "Bravo" to "Charlie"), b.retrieve("Alpha").facts.map { it.from to it.to }.toSet())
        }
    }

    @Test
    fun `nothing found`() = brain { b ->
        assertEquals(Retrieval(emptyList(), emptyList(), "none", emptyList()), b.retrieve("zzyzx"))
    }

    @Test
    fun `a question full-text has no word to look for in finds nothing`() = brain { b ->
        listOf("???", "!", "\"\"", "-", "🤔", "*").forEach { q -> assertEquals(emptyList(), b.retrieve(q).notes, q) }
    }

    @Test
    fun `query punctuation in a question is not an error`() = brain { b ->
        listOf("\"Atlas", "Atlas AND (", "title:Atlas", "Atlas~2^", "-Atlas", "NOT Atlas", "Atlas OR", "[a TO", "/x", "At*", "a\\").forEach { q ->
            b.retrieve(q)
        }
        val named = setOf("2026-03-12-atlas-review.md", "atlas-decisions.md", "beacon-brief.md")
        listOf("Does NOT Atlas", "telemetry -Atlas").forEach { q ->
            assertTrue(b.retrieve(q).notes.map { it.document.id }.any { it in named }, q)
        }
        assertEquals(b.retrieve("atlas").notes, b.retrieve("-Atlas").notes)
        assertEquals(b.retrieve("not atlas").notes, b.retrieve("NOT Atlas").notes)
    }

    @Test
    fun `a possessive finds the notes its word is in`() = brain { b ->
        val named = setOf("2026-03-12-atlas-review.md", "atlas-decisions.md", "beacon-brief.md")
        listOf("Atlas's", "Atlas’s", "ATLAS'S").forEach { q -> assertEquals(named, b.retrieve(q).notes.map { it.document.id }.toSet(), q) }
        assertEquals("beacon-brief.md", b.retrieve("Beacon's").notes.first().document.id)
    }

    @Test
    fun `a name with underscores is found whole, and by its words`() =
        brain(notes("a.md" to "set retry_limit in __init__", "b.md" to "the retry, and its limit")) { b ->
            assertEquals(setOf("a.md", "b.md"), b.retrieve("what is retry_limit?").notes.map { it.document.id }.toSet())
            assertEquals(listOf("a.md"), b.retrieve("__init__").notes.map { it.document.id })
            assertEquals(listOf("a.md"), b.retrieve("set_'").notes.map { it.document.id })
            assertEquals(emptyList(), b.retrieve("___").notes)
        }

    @Test
    fun `notes the extractor finds nothing in are still found, with no graph to walk`() = brain(notes("a.md" to "# Hi\nhello world")) { b ->
        val found = b.retrieve("hello")
        assertEquals(listOf("a.md"), found.notes.map { it.document.id })
        assertEquals("none", found.seededBy)
    }

    @Test
    fun `names that begin or end outside ASCII words are named too`() {
        val docs = notes("a.md" to "Zoë wrote it in C++ with Émile")
        brain(docs, chain("Zoë", "C++", "Émile")) { b ->
            assertEquals(listOf("Zoë"), b.retrieve("Who is Zoë?").seeds.map { it.name })
            assertEquals(listOf("C++"), b.retrieve("why C++?").seeds.map { it.name })
            assertEquals(listOf("Émile"), b.retrieve("and Émile's?").seeds.map { it.name })
        }
    }

    @Test
    fun `a dependency no note states is inferred, with the facts behind it`() = brain { b ->
        val found = b.retrieve("Whose work does Beacon depend on?")
        val inferred = found.inferred.single()
        assertEquals(Triple("Beacon", "DEPENDS_ON_WORK_OF", "Ada"), Triple(inferred.from, inferred.rel, inferred.to))
        assertEquals(
            listOf("Beacon REUSES Sensor-X", "Atlas USES Sensor-X", "Ada WORKS_ON Atlas"),
            inferred.because.map { "${it.from} ${it.rel} ${it.to}" },
        )
        assertTrue(inferred.because.all { !it.sources.isNullOrEmpty() && it in found.facts })
    }

    @Test
    fun `a dependency is inferred for a question that names only the person`() = brain { b ->
        val inferred = b.retrieve("Who depends on Ada?").inferred.single()
        assertEquals("Beacon" to "Ada", inferred.from to inferred.to)
    }

    @Test
    fun `a person on both projects is not inferred`() = brain { b ->
        assertEquals(emptyList(), b.retrieve("Ravi").inferred)
        assertEquals(listOf("Ada"), b.retrieve("Ravi and Beacon").inferred.map { it.to })
    }

    @Test
    fun `what is inferred is not saved`() = brain { b ->
        assertTrue(b.retrieve("Beacon").facts.none { it.rel == "DEPENDS_ON_WORK_OF" })
        assertTrue(b.retrieve("Ada and Beacon").facts.none { it.rel == "DEPENDS_ON_WORK_OF" })
    }

    @Test
    fun `nothing is inferred for a question that names nothing`() = brain { b ->
        val found = b.retrieve("what is the driver")
        assertEquals("mentioned in the top note", found.seededBy)
        assertEquals(emptyList(), found.inferred)
    }

    /** Each line of a note is a fact, its ends spelt name:Kind, so two things can share a name. */
    private val stated = Extractor { doc ->
        fun mention(end: String) = end.split(':').let { (name, kind) -> Mention("$kind:$name", name, kind) }
        val facts = doc.text.lines().map { it.split(' ') }
        Extraction(
            facts.flatMap { (from, _, to) -> listOf(mention(from), mention(to)) }.distinct(),
            facts.map { (from, rel, to) -> RelEdge(mention(from).id, rel, mention(to).id) },
        )
    }

    private fun inferredFrom(question: String, vararg facts: String, use: (Retrieval) -> Unit) =
        brain(notes(*facts.mapIndexed { k, f -> "$k.md" to f }.toTypedArray()), stated) { b -> use(b.retrieve(question)) }

    @Test
    fun `an inference rests on the things it joined, not on others of the same name`() = inferredFrom(
        "Beacon",
        "Juno:Person USES Scope:Tool",
        "Juno:Project USES Scope:Tool",
        "Beacon:Project REUSES Scope:Tool",
        "Ravi:Person WORKS_ON Juno:Project",
    ) { found ->
        val because = found.inferred.single().because
        assertEquals(listOf("2.md"), because[0].sources)
        assertEquals("Project:Juno" to listOf("1.md"), because[1].fromId to because[1].sources)
        assertEquals(2, found.facts.count { it.from == "Juno" && it.rel == Rel.USES }, "two things named Juno use it")
    }

    @Test
    fun `two projects of one name are two inferences`() = inferredFrom(
        "Beacon",
        "Atlas:Project USES Scope:Tool",
        "Beacon:Project REUSES Scope:Tool",
        "Beacon:Programme REUSES Scope:Tool",
        "Ravi:Person WORKS_ON Atlas:Project",
    ) { found -> assertEquals(setOf("Project:Beacon", "Programme:Beacon"), found.inferred.map { it.fromId }.toSet()) }

    @Test
    fun `a dependency reached by two tools is inferred once, from each fact once`() = inferredFrom(
        "Beacon",
        "Atlas:Project USES Scope:Tool",
        "Atlas:Project USES Lathe:Tool",
        "Beacon:Project REUSES Scope:Tool",
        "Beacon:Project REUSES Lathe:Tool",
        "Ravi:Person WORKS_ON Atlas:Project",
        "Zelda:Person WORKS_ON Atlas:Project",
    ) { found ->
        assertEquals(listOf("Ravi", "Zelda"), found.inferred.map { it.to })
        assertTrue(found.inferred.all { it.because.size == 5 && it.because.distinct().size == 5 })
    }

    @Test
    fun `a project reusing its own tool depends on no one`() = inferredFrom(
        "Atlas",
        "Atlas:Project USES Scope:Tool",
        "Atlas:Project REUSES Scope:Tool",
        "Ravi:Person WORKS_ON Atlas:Project",
    ) { found -> assertEquals(emptyList(), found.inferred) }

    @Test
    fun `what is inferred comes in the same order however the notes are ordered`() = inferredFrom(
        "Beacon",
        "Zelda:Person WORKS_ON Atlas:Project",
        "Ravi:Person WORKS_ON Atlas:Project",
        "Beacon:Project REUSES Scope:Tool",
        "Atlas:Project USES Scope:Tool",
    ) { found -> assertEquals(listOf("Ravi", "Zelda"), found.inferred.map { it.to }) }

    @Test
    fun `the graph is every entity and the typed edges alone`() = brain { b ->
        val graph = b.graph()
        assertEquals(setOf("Ada", "Ravi", "Atlas", "Beacon", "Sensor-X", "design review"), graph.entities.map { it.name }.toSet())
        assertTrue(graph.facts.none { it.rel == Rel.MENTIONED_IN })
    }

    @Test
    fun `a graph of nothing is empty`() =
        brain(notes("a.md" to "hello")) { b -> assertEquals(Graph(emptyList(), emptyList()), b.graph()) }

    @Test
    fun `the edges counted are the edges in the graph, each once however many notes say it`() {
        val said = mutableListOf<String>()
        val props = ConnectionProperties(type = DatabaseType.SQLITE, databaseName = dir.resolve("t.db").toString())
        Drivine(DataSourceMap(mapOf("brain" to props))).use {
            val brain = SecondBrain(it, "brain", LexicalEmbedder(), RuleExtractor(), say = said::add)
            val extractions = brain.extractEntities(brain.ingestDocuments(Path.of("docs")))
            brain.buildGraph(extractions, brain.resolveEntities(extractions))
            val stored = it.persistenceManager("brain").query(
                QuerySpecification.withStatement("MATCH ()-[r]->() RETURN count(r) AS result").transform(Int::class.javaObjectType),
            ).single()
            assertEquals(21, stored)
            assertTrue(said.last().contains(": 21 edges"), said.last())
        }
    }

    @Test
    fun `the indexes the model is annotated with are created`() {
        val props = ConnectionProperties(type = DatabaseType.SQLITE, databaseName = dir.resolve("t.db").toString())
        Drivine(DataSourceMap(mapOf("brain" to props))).use {
            SecondBrain(it, "brain", LexicalEmbedder(), RuleExtractor(), say = {})
            val made = it.persistenceManager("brain").indexes.list().map { i -> "${i.kind} ${i.label}.${i.properties}" }.toSet()
            assertTrue(made.containsAll(setOf("VECTOR_INDEX Entity.[embedding]", "FULLTEXT_INDEX Document.[text]")), "$made")
        }
    }

    @Test
    fun `the vector index is as long as the embedder's vectors, and on the brain's database alone`() {
        val props = listOf("other", "brain").associateWith { ConnectionProperties(type = DatabaseType.SQLITE, databaseName = dir.resolve("$it.db").toString()) }
        Drivine(DataSourceMap(props)).use {
            SecondBrain(it, "brain", LexicalEmbedder(128), RuleExtractor(), say = {})
            assertEquals(listOf(128), it.persistenceManager("brain").indexes.list().mapNotNull { i -> i.dimensions })
            assertEquals(emptyList(), it.persistenceManager("other").indexes.list())
        }
    }

    @Test
    fun `a database indexed for an embedder of another length is refused, even with its nodes deleted`() {
        val props = ConnectionProperties(type = DatabaseType.SQLITE, databaseName = dir.resolve("t.db").toString())
        Drivine(DataSourceMap(mapOf("brain" to props))).use {
            repeat(2) { _ -> SecondBrain(it, "brain", LexicalEmbedder(256), RuleExtractor(), say = {}) } // the same one again is fine
            it.persistenceManager("brain").execute(QuerySpecification.withStatement("MATCH (n) DETACH DELETE n"))
            val refused = assertFailsWith<DrivineException> { SecondBrain(it, "brain", LexicalEmbedder(128), RuleExtractor(), say = {}) }
            assertTrue("VECTOR_INDEX on Entity[embedding]" in refused.message.orEmpty(), refused.message)
        }
    }

    @Test
    fun `sources and people are sorted, whatever order the store gives them in`() {
        // Made last to first, so that the order they are found in is not the one they are said in.
        val facts = "Atlas:Project USES Scope:Tool\nAtlas:Project DISCUSSED_AT review:Event"
        val docs = notes("a.md" to "Ada:Person ATTENDED review:Event\n$facts", "b.md" to "Zelda:Person ATTENDED review:Event\n$facts")
        val props = ConnectionProperties(type = DatabaseType.SQLITE, databaseName = dir.resolve("t.db").toString())
        Drivine(DataSourceMap(mapOf("brain" to props))).use {
            val brain = SecondBrain(it, "brain", LexicalEmbedder(), stated, resolveThreshold = Double.POSITIVE_INFINITY, say = {})
            val extractions = brain.extractEntities(brain.ingestDocuments(docs))
            brain.buildGraph(extractions.reversed(), brain.resolveEntities(extractions))
            assertEquals(listOf("a.md", "b.md"), brain.graph().facts.single { f -> f.rel == Rel.USES }.sources)

            val out = ByteArrayOutputStream()
            val stdout = System.out
            System.setOut(PrintStream(out))
            try { brain.ask("Atlas", "Project:Atlas") } finally { System.setOut(stdout) }
            assertTrue("Sources: Ada:Person ATTENDED review:Event, Zelda:Person ATTENDED review:Event" in out.toString(), "$out")
            assertTrue("attended by Ada and Zelda." in out.toString(), "$out")
        }
    }
}
