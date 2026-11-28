package dev.drivine.secondbrain

/** One entity mentioned in a document. `id` is derived from the surface form, so two spellings
 *  of the same thing ("Sensor-X" vs "Sensor X") start life as two different ids — the resolve
 *  step is what merges them. */
data class Mention(val id: String, val name: String, val kind: String)

/** A typed relationship between two mentions, by their surface-form ids. */
data class RelEdge(val fromId: String, val type: String, val toId: String)

/** What an extractor pulls out of a single document. */
data class Extraction(val mentions: List<Mention>, val rels: List<RelEdge>)

/**
 * Turns a document's prose into typed entities and the relationships between them.
 *
 * The whole pipeline talks to this interface. The default [RuleExtractor] is deterministic and
 * offline so the demo is reproducible; for open-domain text this is exactly the seam where you
 * put a single LLM call ("read this note, return the people / projects / tools / events and how
 * they connect, as JSON"). Nothing downstream changes.
 */
fun interface Extractor {
    fun extract(doc: Document): Extraction
}

/**
 * A small, pattern-based extractor — enough to turn the sample notes into a graph with zero
 * setup. It intentionally keeps surface spelling in the id ("Sensor-X" vs "Sensor X"), so the
 * resolve step has a real duplicate to catch with vector search.
 */
class RuleExtractor : Extractor {
    private val people = listOf("Ada", "Ravi") // a tiny gazetteer; an LLM would not need one
    private val projectRe = Regex("""Project\s+([A-Z][a-zA-Z]+)""")
    private val toolRe = Regex("""Sensor[\s-][A-Z]""")
    private val eventPhrase = "design review"

    override fun extract(doc: Document): Extraction {
        val text = doc.text
        val mentions = LinkedHashMap<String, Mention>()
        fun add(id: String, name: String, kind: String) = mentions.put(id, Mention(id, name, kind))

        for (p in people) {
            if (Regex("""\b$p\b""").containsMatchIn(text)) add("person:${p.lowercase()}", p, "Person")
        }
        for (m in projectRe.findAll(text)) {
            val distinctive = m.groupValues[1] // "Atlas" — embed the distinctive token, not "Project"
            add("project:${distinctive.lowercase()}", distinctive, "Project")
        }
        for (m in toolRe.findAll(text)) {
            val surface = m.value // "Sensor-X" or "Sensor X"
            add("tool:${surface.lowercase()}", surface, "Tool")
        }
        if (text.contains(eventPhrase, ignoreCase = true)) {
            add("event:$eventPhrase", eventPhrase, "Event")
        }

        val byKind = mentions.values.groupBy { it.kind }
        val persons = byKind["Person"].orEmpty()
        val projects = byKind["Project"].orEmpty()
        val tools = byKind["Tool"].orEmpty()
        val events = byKind["Event"].orEmpty()
        val reuses = text.contains("reuse", ignoreCase = true)

        val rels = buildList {
            for (pr in projects) for (p in persons) add(RelEdge(p.id, Rel.WORKS_ON, pr.id))
            for (pr in projects) for (t in tools) {
                add(RelEdge(pr.id, if (reuses) Rel.REUSES else Rel.USES, t.id))
            }
            for (e in events) {
                for (pr in projects) add(RelEdge(pr.id, Rel.DISCUSSED_AT, e.id))
                for (p in persons) add(RelEdge(p.id, Rel.ATTENDED, e.id))
            }
        }
        return Extraction(mentions.values.toList(), rels)
    }
}
