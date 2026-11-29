package dev.drivine.secondbrain

import org.drivine.Drivine
import org.drivine.connection.ConnectionProperties
import org.drivine.connection.DataSourceMap
import org.drivine.connection.DatabaseType
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteIfExists

/**
 * A second brain in one file.
 *
 *   docs/ (plain notes)  ->  entities  ->  resolve duplicates  ->  graph  ->  sourced answer
 *
 * No server, no vector database, no search cluster — graph, full-text (BM25) and vector search
 * all live in a single SQLite file, through Drivine (drivine4j). Outgrow the file and the same
 * model and the same Cypher move to Postgres, Oracle or a graph engine by changing one line: the
 * connection below.
 */
fun main(args: Array<String>) {
    val docsDir = Path.of(args.getOrElse(0) { "docs" })
    val dbFile = Path.of(args.getOrElse(1) { "brain.db" })
    dbFile.deleteIfExists() // fresh run each time, for the demo
    Files.deleteIfExists(Path.of("$dbFile-wal"))
    Files.deleteIfExists(Path.of("$dbFile-shm"))

    println("Building a second brain in one file: ${dbFile.toAbsolutePath()}\n")

    Drivine(
        DataSourceMap(
            mapOf(
                // One line to scale: swap DatabaseType.SQLITE for POSTGRES/ORACLE/NEO4J (+ host/credentials)
                // and the same fragments and Cypher below run unchanged.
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
            embedder = LexicalEmbedder(),
            extractor = RuleExtractor(),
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
    println("\nOne SQLite file. Want it finished and running today? -> Embabel Worlds.")
}
