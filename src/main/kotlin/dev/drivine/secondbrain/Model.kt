package dev.drivine.secondbrain

import org.drivine.annotation.FullTextIndex
import org.drivine.annotation.NodeFragment
import org.drivine.annotation.NodeId
import org.drivine.annotation.VectorIndex
import org.drivine.schema.SimilarityFunction

/**
 * A source document — one of the raw notes in `docs/`.
 *
 * `text` is full-text (BM25) searchable. On SQLite the search is exact — Drivine scores every
 * node of the label with the same BM25 as Postgres; there is no separate search cluster.
 */
@NodeFragment(labels = ["Document"])
data class Document(
    @NodeId val id: String, // the file name
    val title: String,
    @FullTextIndex val text: String,
)

/**
 * An entity extracted from the documents: a Person, Project, Tool or Event.
 *
 * `embedding` is vector-searchable. On SQLite the nearest-neighbour search is exact brute force
 * (cosine), not ANN — fine for a personal corpus. On Postgres (pgvector) or Oracle the same annotation
 * makes a real ANN index, which [SecondBrain] creates.
 */
@NodeFragment(labels = ["Entity"])
data class Entity(
    @NodeId val id: String, // derived from the surface form, so duplicates start out distinct
    val name: String,
    val kind: String, // Person | Project | Tool | Event
    @VectorIndex(similarity = SimilarityFunction.COSINE) val embedding: List<Float>? = null,
)

/** Relationship types used in the graph. */
object Rel {
    const val WORKS_ON = "WORKS_ON" // Person  -> Project
    const val USES = "USES" // Project -> Tool
    const val REUSES = "REUSES" // Project -> Tool (shared from another project)
    const val DISCUSSED_AT = "DISCUSSED_AT" // Project -> Event
    const val ATTENDED = "ATTENDED" // Person  -> Event
    const val MENTIONED_IN = "MENTIONED_IN" // Entity  -> Document (provenance, for citations)
}
