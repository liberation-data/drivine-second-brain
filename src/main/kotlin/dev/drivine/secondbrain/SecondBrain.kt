package dev.drivine.secondbrain

import org.drivine.Drivine
import org.drivine.manager.nodeRef
import org.drivine.query.QuerySpecification
import org.drivine.query.transform
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

/** One row of a sourced answer: a fact plus the documents it came from. */
data class Finding(val project: String?, val tool: String?, val source: String?)

/** A person who attended the event where a project was discussed. */
data class Attendance(val event: String?, val person: String?)

/** An entity as the graph holds it, without its embedding. */
data class EntityRef(val id: String?, val name: String?, val kind: String?)

/** One typed edge between two entities, with the titles of the notes that mention both ends. */
data class Fact(val from: String?, val rel: String?, val to: String?, val sources: List<String>?)

/** A note found by full-text search, and its BM25 score. */
data class FoundNote(val document: Document, val score: Double)

/**
 * What [SecondBrain.retrieve] found for a question: the notes full-text search ranked, the entities the question
 * is about (and how they were found), and the facts the graph holds around them.
 */
data class Retrieval(
    val notes: List<FoundNote>,
    val seeds: List<EntityRef>,
    val seededBy: String,
    val facts: List<Fact>,
)

/**
 * A "second brain" built on one SQLite file with Drivine: documents -> entities ->
 * relationships -> graph -> retrieval -> sourced answer. Each of the six steps is its own
 * method so it reads top-to-bottom.
 */
class SecondBrain(
    drivine: Drivine,
    database: String,
    private val embedder: Embedder,
    private val extractor: Extractor,
    private val resolveThreshold: Double = 0.70,
) {
    private val gom = drivine.graphObjectManager(database)
    private val pm = drivine.persistenceManager(database)

    /** Step 1 — documents in. Read the notes and store each as a full-text-searchable node. */
    fun ingestDocuments(dir: Path): List<Document> {
        val docs = dir.listDirectoryEntries()
            .filter { it.extension == "md" }
            .sortedBy { it.name }
            .map { file ->
                val text = file.readText()
                val title = text.lineSequence().firstOrNull { it.isNotBlank() }
                    ?.removePrefix("#")?.trim() ?: file.name
                Document(id = file.name, title = title, text = text)
            }
        gom.saveAll(docs)
        println("  [1] documents : ${docs.size} notes -> one SQLite file")
        return docs
    }

    /** Step 2 — entities. Turn each note's prose into typed things (here via [extractor]). */
    fun extractEntities(docs: List<Document>): List<Pair<Document, Extraction>> {
        val out = docs.map { it to extractor.extract(it) }
        val total = out.sumOf { it.second.mentions.size }
        println("  [2] entities  : $total mentions (duplicates still distinct at this point)")
        return out
    }

    /**
     * Step 3 — resolve. Two spellings of one thing ("Sensor-X" / "Sensor X") come out of
     * extraction as different ids. Exact match won't join them; nearest-neighbour vector search
     * will. Returns a surface-id -> canonical-id map and saves one node per real entity.
     */
    fun resolveEntities(extractions: List<Pair<Document, Extraction>>): Map<String, String> {
        val canonical = LinkedHashMap<String, String>() // surface id -> canonical id
        for ((_, ex) in extractions) {
            for (m in ex.mentions) {
                if (m.id in canonical) continue
                val vec = embedder.embed(m.name)
                val hit = gom.loadNearest(Entity::class.java, vec, topK = 5)
                    .firstOrNull { it.value.kind == m.kind && it.score >= resolveThreshold }
                if (hit != null) {
                    canonical[m.id] = hit.value.id
                    println("  [3] resolve   : \"${m.name}\" -> same as \"${hit.value.name}\" (score ${"%.3f".format(hit.score)})")
                } else {
                    gom.save(Entity(id = m.id, name = m.name, kind = m.kind, embedding = vec))
                    canonical[m.id] = m.id
                }
            }
        }
        val kinds = canonical.values.distinct().size
        println("  [3] resolve   : $kinds distinct entities after merge")
        return canonical
    }

    /** Step 4 — graph. Create the typed edges and a provenance edge back to each source note. */
    fun buildGraph(extractions: List<Pair<Document, Extraction>>, canonical: Map<String, String>) {
        var edges = 0
        for ((doc, ex) in extractions) {
            for (r in ex.rels) {
                val from = canonical.getValue(r.fromId)
                val to = canonical.getValue(r.toId)
                if (gom.edges.relate(nodeRef<Entity>(from), nodeRef<Entity>(to), r.type)) edges++
            }
            for (m in ex.mentions) {
                val from = canonical.getValue(m.id)
                if (gom.edges.relate(nodeRef<Entity>(from), nodeRef<Document>(doc.id), Rel.MENTIONED_IN)) edges++
            }
        }
        println("  [4] graph     : $edges edges (typed relationships + provenance)")
    }

    /**
     * Step 5 + 6 — retrieval and a sourced answer. Full-text finds the relevant notes; the graph
     * walks from the entity named in the question to what it connects to; every fact comes back
     * with the documents it rests on.
     */
    fun ask(question: String, seedEntityId: String) {
        println("\nQ: $question\n")

        val notes = gom.loadMatching(Document::class.java, question, topK = 3)
        println("  full-text (BM25) top notes:")
        notes.forEach { println("    - ${it.value.title}  (score ${"%.3f".format(it.score)})") }

        val findings = pm.query(
            QuerySpecification
                .withStatement(
                    """
                    MATCH (p:Entity {id: ${'$'}id})-[:USES|REUSES]->(t:Entity)
                    MATCH (p)-[:MENTIONED_IN]->(d:Document)<-[:MENTIONED_IN]-(t)
                    RETURN { project: p.name, tool: t.name, source: d.title } AS result
                    """.trimIndent(),
                )
                .bind(mapOf("id" to seedEntityId))
                .transform(Finding::class.java),
        )
        val attendees = pm.query(
            QuerySpecification
                .withStatement(
                    """
                    MATCH (p:Entity {id: ${'$'}id})-[:DISCUSSED_AT]->(e:Entity)<-[:ATTENDED]-(person:Entity)
                    RETURN { event: e.name, person: person.name } AS result
                    """.trimIndent(),
                )
                .bind(mapOf("id" to seedEntityId))
                .transform(Attendance::class.java),
        )

        println("\n  answer (graph-walked, with sources):")
        val tool = findings.firstOrNull()?.tool
        val sources = findings.mapNotNull { it.source }.distinct()
        val project = findings.firstOrNull()?.project ?: seedEntityId
        if (tool != null) {
            println("    $project uses $tool for telemetry.")
            println("    Sources: ${sources.joinToString(", ")}")
        }
        val people = attendees.mapNotNull { it.person }.distinct()
        val event = attendees.firstOrNull()?.event
        if (people.isNotEmpty()) {
            println("    Decided at the $event, attended by ${people.joinToString(" and ")}.")
        }
    }

    /**
     * Retrieval for any question, as the app uses it: full-text finds the notes, the question's entities seed the
     * graph walk, and the walk returns every fact within two hops of them, each with the notes it rests on.
     *
     * The entities are the ones the question names (spelling-insensitive, so "Sensor X" finds "Sensor-X"). A question
     * that names none is seeded by the entities of the note full-text ranked first.
     */
    fun retrieve(question: String, topNotes: Int = 3): Retrieval {
        val notes = gom.loadMatching(Document::class.java, question, topK = topNotes)
            .map { FoundNote(it.value, it.score) }
        val asked = normalise(question)
        var seeds = allEntities().filter { e ->
            e.name?.let { Regex("""\b${Regex.escape(normalise(it))}\b""").containsMatchIn(asked) } == true
        }
        var seededBy = "named in the question"
        if (seeds.isEmpty() && notes.isNotEmpty()) {
            seeds = entitiesIn(notes.first().document.id)
            seededBy = "mentioned in the top note"
        }
        if (seeds.isEmpty()) return Retrieval(notes, emptyList(), "none", emptyList())
        val ids = seeds.mapNotNull { it.id }
        return Retrieval(notes, seeds, seededBy, factsAround((ids + neighbours(ids)).distinct()))
    }

    private fun allEntities(): List<EntityRef> = pm.query(
        QuerySpecification
            .withStatement("MATCH (e:Entity) RETURN { id: e.id, name: e.name, kind: e.kind } AS result")
            .transform(EntityRef::class.java),
    )

    /** The entities a note mentions, by its provenance edges. */
    fun entitiesIn(documentId: String): List<EntityRef> = pm.query(
        QuerySpecification
            .withStatement(
                """
                MATCH (e:Entity)-[:MENTIONED_IN]->(:Document {id: ${'$'}doc})
                RETURN { id: e.id, name: e.name, kind: e.kind } AS result
                """.trimIndent(),
            )
            .bind(mapOf("doc" to documentId))
            .transform(EntityRef::class.java),
    )

    private fun neighbours(ids: List<String>): List<String> = pm.query(
        QuerySpecification
            .withStatement(
                """
                MATCH (s:Entity)-[]-(n:Entity) WHERE s.id IN ${'$'}ids
                RETURN DISTINCT n.id AS result
                """.trimIndent(),
            )
            .bind(mapOf("ids" to ids))
            .transform(String::class.java),
    )

    private fun factsAround(ids: List<String>): List<Fact> = pm.query(
        QuerySpecification
            .withStatement(
                """
                MATCH (a:Entity)-[r]->(b:Entity) WHERE a.id IN ${'$'}ids OR b.id IN ${'$'}ids
                OPTIONAL MATCH (a)-[:MENTIONED_IN]->(d:Document)<-[:MENTIONED_IN]-(b)
                WITH a, r, b, collect(DISTINCT d.title) AS sources
                RETURN { from: a.name, rel: type(r), to: b.name, sources: sources } AS result
                """.trimIndent(),
            )
            .bind(mapOf("ids" to ids))
            .transform(Fact::class.java),
    )

    private fun normalise(text: String) = text.lowercase().replace(Regex("""[\s\-_]+"""), " ")
}
