package dev.drivine.secondbrain

import org.drivine.Drivine
import org.drivine.connection.ConnectionProperties
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseType
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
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
        val found = b.retrieve("what is sampling")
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
}
