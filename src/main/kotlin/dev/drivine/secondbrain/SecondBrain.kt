package dev.drivine.secondbrain

import org.drivine.Drivine
import org.drivine.manager.nodeRef
import org.drivine.query.QuerySpecification
import org.drivine.query.transform
import org.drivine.schema.SchemaCatalog
import org.drivine.schema.SchemaManager
import org.drivine.schema.VectorDimensionProvider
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

/**
 * One typed edge between two entities, with the ids of the notes that mention both ends: two notes can share a title.
 * The ends have their ids too, since two entities can share a name.
 */
data class Fact(
    val from: String?, val rel: String?, val to: String?, val sources: List<String>?,
    val fromId: String? = null, val toId: String? = null,
)

/** A fact no note states, and the stated facts a rule drew it from. Each of those carries its own notes. */
data class Inferred(
    val from: String, val rel: String, val to: String, val because: List<Fact>,
    val fromId: String? = null, val toId: String? = null,
)

/** The four ends [SecondBrain] joins to infer that a project depends on a person's work. */
data class Dependency(
    val projectId: String, val project: String, val toolId: String, val tool: String,
    val builderId: String, val builder: String, val personId: String, val person: String,
)

/** A note found by full-text search, and its BM25 score. */
data class FoundNote(val document: Document, val score: Double)

/** The entities and the typed edges between them, as [SecondBrain.graph] reads them. */
data class Graph(val entities: List<EntityRef>, val facts: List<Fact>)

/**
 * What [SecondBrain.retrieve] found for a question: the notes full-text search ranked, the entities the question
 * is about (and how they were found), the facts the graph holds around them, and what a rule infers from the graph.
 */
data class Retrieval(
    val notes: List<FoundNote>,
    val seeds: List<EntityRef>,
    val seededBy: String,
    val facts: List<Fact>,
    val inferred: List<Inferred> = emptyList(),
)

/**
 * A "second brain" built on one SQLite file with Drivine: documents -> entities ->
 * relationships -> graph -> retrieval -> sourced answer. Each of the six steps is its own
 * method so it reads top-to-bottom.
 *
 * Making one creates the indexes [Document] and [Entity] are annotated with. SQLite searches without them, and a
 * server may not: Neo4j refuses a search that has no index. The embedder says how long a vector is.
 */
class SecondBrain(
    drivine: Drivine,
    database: String,
    private val embedder: Embedder,
    private val extractor: Extractor,
    private val resolveThreshold: Double = 0.70,
    private val say: (String) -> Unit = ::println,
) {
    private val gom = drivine.graphObjectManager(database)
    private val pm = drivine.persistenceManager(database)

    init {
        val dimensions = VectorDimensionProvider { _, _ -> embedder.embed("dimensions").size }
        val indexes = SchemaCatalog.fromFragments(dimensions, Document::class, Entity::class).forDatabase(database)
        SchemaManager(drivine.persistenceManagerFactory, drivine.databaseRegistry, listOf(indexes)).enforce()
    }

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
        say("  [1] documents : ${docs.size} notes -> one SQLite file")
        return docs
    }

    /** Step 2 — entities. Turn each note's prose into typed things (here via [extractor]). */
    fun extractEntities(docs: List<Document>): List<Pair<Document, Extraction>> {
        val out = docs.map { it to extractor.extract(it) }
        val total = out.sumOf { it.second.mentions.size }
        say("  [2] entities  : $total mentions (duplicates still distinct at this point)")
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
                    say("  [3] resolve   : \"${m.name}\" -> same as \"${hit.value.name}\" (score ${"%.3f".format(hit.score)})")
                } else {
                    gom.save(Entity(id = m.id, name = m.name, kind = m.kind, embedding = vec))
                    canonical[m.id] = m.id
                }
            }
        }
        val kinds = canonical.values.distinct().size
        say("  [3] resolve   : $kinds distinct entities after merge")
        return canonical
    }

    /** Step 4 — graph. Create the typed edges and a provenance edge back to each source note. */
    fun buildGraph(extractions: List<Pair<Document, Extraction>>, canonical: Map<String, String>) {
        // Two notes can say the same thing, and relating twice is still one edge.
        val edges = mutableSetOf<Triple<String, String, String>>()
        for ((doc, ex) in extractions) {
            for (r in ex.rels) {
                val from = canonical.getValue(r.fromId)
                val to = canonical.getValue(r.toId)
                if (gom.edges.relate(nodeRef<Entity>(from), nodeRef<Entity>(to), r.type)) edges += Triple(from, r.type, to)
            }
            for (m in ex.mentions) {
                val from = canonical.getValue(m.id)
                if (gom.edges.relate(nodeRef<Entity>(from), nodeRef<Document>(doc.id), Rel.MENTIONED_IN)) edges += Triple(from, Rel.MENTIONED_IN, doc.id)
            }
        }
        say("  [4] graph     : ${edges.size} edges (typed relationships + provenance)")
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
        val sources = findings.mapNotNull { it.source }.distinct().sorted()
        val project = findings.firstOrNull()?.project ?: seedEntityId
        if (tool != null) {
            println("    $project uses $tool for telemetry.")
            println("    Sources: ${sources.joinToString(", ")}")
        }
        val people = attendees.mapNotNull { it.person }.distinct().sorted()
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
        val words = searchWords(question)
        val notes = if (words.isEmpty()) emptyList() else gom.loadMatching(Document::class.java, words, topK = topNotes)
            .map { FoundNote(it.value, it.score) }
        val asked = normalise(question)
        var seeds = allEntities().filter { e ->
            e.name?.let { Regex("""(?<!$WORD)${Regex.escape(normalise(it))}(?!$WORD)""").containsMatchIn(asked) } == true
        }
        var seededBy = NAMED
        if (seeds.isEmpty() && notes.isNotEmpty()) {
            seeds = entitiesIn(notes.first().document.id)
            seededBy = "mentioned in the top note"
        }
        if (seeds.isEmpty()) return Retrieval(notes, emptyList(), "none", emptyList())
        val ids = seeds.mapNotNull { it.id }
        // Only what the question names: the top note's entities are a guess, too thin to infer from.
        val inferred = if (seededBy == NAMED) dependencies(ids) else emptyList()
        // What an inference rests on can be further away than the walk goes, and it is shown with its notes too.
        val facts = (factsAround((ids + neighbours(ids)).distinct()) + inferred.flatMap { it.because }).distinctBy { Triple(it.fromId, it.rel, it.toId) }
        return Retrieval(notes, seeds, seededBy, facts, inferred)
    }

    /**
     * One rule, in Cypher: a project that reuses a tool depends on the work of whoever works on the project using it,
     * unless they are on both. No note need say so; the graph does, once resolution has made the tool one node.
     */
    private fun dependencies(ids: List<String>): List<Inferred> {
        val found = pm.query(
            QuerySpecification
                .withStatement(
                    """
                    MATCH (b:Entity)-[:REUSES]->(t:Entity)<-[:USES]-(a:Entity)<-[:WORKS_ON]-(p:Entity)
                    WHERE a.id <> b.id AND (b.id IN ${'$'}ids OR p.id IN ${'$'}ids) AND NOT (p)-[:WORKS_ON]->(b)
                    RETURN DISTINCT { projectId: b.id, project: b.name, toolId: t.id, tool: t.name,
                                      builderId: a.id, builder: a.name, personId: p.id, person: p.name } AS result
                    """.trimIndent(),
                )
                .bind(mapOf("ids" to ids))
                .transform(Dependency::class.java),
        )
        // Sorted, as a query without an order comes back in the store's: the same question reads the same every time.
        val ordered = found.sortedWith(compareBy({ it.project }, { it.person }, { it.projectId }, { it.personId }, { it.tool }, { it.toolId }, { it.builderId }))
        return ordered.groupBy { it.projectId to it.personId }.values.map { paths ->
            val stated = factsAround(paths.flatMap { listOf(it.projectId, it.toolId, it.builderId, it.personId) }.distinct())
            fun fact(from: String, rel: String, to: String) = stated.first { it.fromId == from && it.rel == rel && it.toId == to }
            Inferred(paths[0].project, DEPENDS_ON_WORK_OF, paths[0].person, paths.flatMap {
                listOf(fact(it.projectId, Rel.REUSES, it.toolId), fact(it.builderId, Rel.USES, it.toolId), fact(it.personId, Rel.WORKS_ON, it.builderId))
            }.distinct(), paths[0].projectId, paths[0].personId)
        }
    }

    /**
     * The question's words alone. Full-text reads a query language, in which a question's punctuation and capitals can
     * be operators ("NOT", a leading "-") and a query with no word in it is an error; a question is neither. The index keeps a
     * possessive whole, so "Atlas's" is searched as "Atlas" too, and "Sensor_X", which it also keeps whole, as its words.
     */
    private fun searchWords(question: String) =
        Regex("""_*[\p{L}\p{Nd}][\p{L}\p{M}\p{Nd}_'’]*""").findAll(question).map { it.value.lowercase() }
            .flatMap { word ->
                val plain = word.replace(Regex("['’]s$"), "")
                (listOf(word, plain) + plain.split('_').filter { part -> part.any(Char::isLetterOrDigit) }).distinct()
            }.joinToString(" ")

    /** The whole graph of entities, for drawing: every entity, and every typed edge between two of them. */
    fun graph(): Graph = allEntities().let { all -> Graph(all, if (all.isEmpty()) emptyList() else factsAround(all.mapNotNull { it.id })) }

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
                WITH a, r, b, collect(DISTINCT d.id) AS sources
                RETURN { from: a.name, rel: type(r), to: b.name, sources: sources, fromId: a.id, toId: b.id } AS result
                """.trimIndent(),
            )
            .bind(mapOf("ids" to ids))
            .transform(Fact::class.java),
    ).map { it.copy(sources = it.sources?.sorted()) } // collect() promises no order, and the stores' differ

    private fun normalise(text: String) = text.lowercase().replace(Regex("""[\s\-_]+"""), " ")

    private companion object {
        const val NAMED = "named in the question"

        /** Inferred at question time and never saved, so the graph holds only what the notes state. */
        const val DEPENDS_ON_WORK_OF = "DEPENDS_ON_WORK_OF"

        /** A character of a word in any language: \b knows ASCII's alone, so it would never find "Zoë" or "C++". */
        const val WORD = """[\p{L}\p{M}\p{N}_]"""
    }
}
