package dev.drivine.secondbrain

import org.drivine.Drivine
import org.drivine.connection.ConnectionProperties
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseType
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteIfExists

/**
 * The same six-step second brain as [main], but with real on-device embeddings from fornax4j
 * instead of the lexical fallback. Everything else — the fragments, the resolve step, the graph,
 * the Cypher — is identical; that's the point of the [Embedder] seam.
 *
 * Run with `./gradlew runFornax` (add `-Dfornax.allowCpu=true` if you have no GPU).
 *
 * The resolve threshold is higher here than the lexical default: real semantic vectors put even
 * unrelated short names at a moderate cosine, so we demand a closer match to call two the same.
 */
fun main(args: Array<String>) {
    requireModels(DemoModel.EMBEDDING)
    val docsDir = Path.of(args.getOrElse(0) { "docs" })
    val dbFile = Path.of(args.getOrElse(1) { "brain.db" })
    dbFile.deleteIfExists()
    Files.deleteIfExists(Path.of("$dbFile-wal"))
    Files.deleteIfExists(Path.of("$dbFile-shm"))

    println("Building a second brain in one file — real on-device embeddings via fornax4j: ${dbFile.toAbsolutePath()}\n")

    Fornax4jEmbedder().use { embedder ->
        Drivine(
            DataSourceMap(
                mapOf(
                    "brain" to ConnectionProperties(
                        type = DatabaseType.SQLITE,
                        databaseName = dbFile.toString(),
                    ),
                ),
            ),
        ).use { drivine ->
            val brain = SecondBrain(
                drivine = drivine,
                database = "brain",
                embedder = embedder,
                extractor = RuleExtractor(),
                resolveThreshold = 0.90,
            )
            val docs = brain.ingestDocuments(docsDir)
            val extractions = brain.extractEntities(docs)
            val canonical = brain.resolveEntities(extractions)
            brain.buildGraph(extractions, canonical)
            brain.ask(
                question = "What telemetry does Atlas use and where was that decided?",
                seedEntityId = "project:atlas",
            )
        }
    }
    println("\nReal embeddings, one SQLite file, on your own machine. Want it finished today? -> Embabel Worlds.")
}
