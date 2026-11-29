# A second brain in one file

Build a personal knowledge graph — a "second brain" — from a folder of plain notes, and ask
questions that come back **with their sources**. Graph, full-text (BM25) and vector search all
live in **one SQLite file**. No server. No vector database. No separate search cluster.

It follows the now-familiar recipe:

```
documents  →  entities  →  resolve duplicates  →  relationships  →  graph  →  sourced answer
```

…and it's about 150 lines of Kotlin on [Drivine](https://drivine.org) (`drivine4j`). The same
model and the same Cypher move to Postgres, Oracle or a graph engine by changing **one line** —
the connection.

## Run it

```bash
./gradlew run
```

No API keys, no network, no model download — it runs fully offline and the same way every time.
It reads the notes in [`docs/`](docs/), builds `brain.db` in the project root, and prints each
step followed by a sourced answer.

Requires a JDK (21+). The only dependencies are `drivine4j` and the SQLite JDBC driver.

## The six steps, in the code

Everything is in [`src/main/kotlin/dev/drivine/secondbrain/`](src/main/kotlin/dev/drivine/secondbrain/).
Each step is a method on [`SecondBrain`](src/main/kotlin/dev/drivine/secondbrain/SecondBrain.kt):

| Step | What happens | Where |
|------|--------------|-------|
| 1. Documents | Read the notes; store each as a full-text node | `ingestDocuments` |
| 2. Entities | Turn prose into typed things — Person / Project / Tool / Event | `extractEntities` |
| 3. Resolve | "Sensor-X" and "Sensor X" are the same thing — **vector search** catches what exact match misses | `resolveEntities` |
| 4. Graph | Typed edges + a provenance edge back to every source note | `buildGraph` |
| 5–6. Retrieve + answer | Full-text finds the notes, the graph walks the relationships, the answer carries its **citations** | `ask` |

The data model — `Document`, `Entity`, and the relationship types — is in
[`Model.kt`](src/main/kotlin/dev/drivine/secondbrain/Model.kt). Note the two annotations that do
the work: `@FullTextIndex` on the document text and `@VectorIndex` on the entity embedding.

## What's real, and what you'd swap for production

This repo is honest about its moving parts so you can see exactly where Drivine ends and your
models begin:

- **The storage, resolve and retrieval are real Drivine.** `saveAll`, `loadNearest` (exact cosine
  KNN), `loadMatching` (BM25), `edges.relate`, and Cypher compiled to SQL — all running on one
  SQLite file. On SQLite the vector and full-text searches are **exact brute force**, not an ANN
  index: perfect for a personal corpus, and they become a real ANN index unchanged on Postgres
  (pgvector) or Oracle.
- **The embedder** ([`Embedder.kt`](src/main/kotlin/dev/drivine/secondbrain/Embedder.kt)) is a
  small, dependency-free *lexical* embedder (character-trigram hashing) so the demo runs offline
  and reproducibly. It genuinely places "Sensor-X" near "Sensor X" — the duplicate is caught by
  real vector search, not a lookup table — but it keys off characters, not meaning. For
  open-domain text, implement `Embedder` with a sentence-transformer (DJL/ONNX) or an embedding
  API. Nothing else changes.
- **The extractor** ([`Extractor.kt`](src/main/kotlin/dev/drivine/secondbrain/Extractor.kt)) is
  rules-based for the same reason. In production this is the one place an LLM belongs: "read this
  note, return the people / projects / tools / events and how they connect." Implement
  `Extractor` and the rest of the pipeline is untouched.

## Real on-device embeddings with fornax4j

The lexical default keeps the repo zero-setup, but you can see the real thing. [fornax4j](https://fornax4j.org)
is a JVM engine that runs GGUF models locally (llama.cpp under the hood) — LLMs, vision, speech,
and **embeddings**. Swapping it in is one class, [`Fornax4jEmbedder`](src/fornax/kotlin/dev/drivine/secondbrain/Fornax4jEmbedder.kt),
which loads Qwen3-Embedding 0.6B and returns real semantic vectors — on your own machine, no
embedding API, nothing leaving the box:

```bash
./gradlew runFornax                     # on a GPU (Vulkan on Linux, Metal on macOS)
./gradlew runFornax -Dfornax.allowCpu=true   # or on the CPU
```

First run fetches the model (~600 MB) into the Hugging Face cache; after that it's offline too.
Needs JDK 22+ (fornax4j's native engine). Now the whole second brain — embeddings, graph,
full-text and vector search — runs locally end to end, and still in one SQLite file. The rest of
the pipeline is byte-for-byte the same; only the `Embedder` changed.

## The app

The same second brain with a page to ask it questions: your notes on one side, an answer with its
sources on the other, each source a click away from the note it came from.

```bash
./gradlew app                           # http://127.0.0.1:5193, on a GPU (Vulkan on Linux, Metal on macOS)
./gradlew app -Dfornax.allowCpu=true    # on the CPU (the model's answers will be slow)
./gradlew app --args="--ask 'Who leads Beacon?'"   # one question in the terminal, no page
./gradlew app --args="--no-llm" -Dapp.lexical=true # no models at all: what retrieval finds, no written answer
```

Ask anything about the notes:

1. Full-text (BM25) finds the notes the question is about.
2. The entities the question names ("Sensor X" finds Sensor-X) start the graph walk. A question that
   names none starts from the entities of the note full-text ranked first.
3. The walk gathers every fact within two hops, each with the notes that mention both its ends.
4. A local model, Qwen3 4B Instruct through fornax4j, writes the answer from those facts and notes
   alone, and cites them. The first run downloads it (~2.5 GB); after that everything runs offline,
   and nothing leaves your machine.

The page is [desk](https://github.com/liberation-data/desk), from `web/`, built into
`src/app/resources/web` (committed, so running the app needs no Node). To change it: `cd web`,
`npm install`, then `npm run dev` with `./gradlew app --args="--no-open"` running, and
`npm run build` to rebuild what ships.

**To try your own notes,** put Markdown files in `docs/`. The sample extractor only knows the sample
notes' people, projects, tools and events (it is rules, not a model), so your notes will be found by
full-text search, but their entities won't be in the graph until you write an `Extractor` for them.
Connecting live systems, deciding who can see what, and agents that act on what they find are the
rest of the way to production — which is what [Embabel Worlds](https://worlds.embabel.com) is.

## Scale without a rewrite

When the file isn't enough, change the connection — not the code:

```kotlin
"brain" to ConnectionProperties(
    type = DatabaseType.SQLITE,          // → POSTGRES / ORACLE (+ host & credentials)
    databaseName = dbFile.toString(),
)
```

The fragments, the `@VectorIndex`/`@FullTextIndex` annotations and every Cypher query run
unchanged. On Postgres and Oracle the brute-force searches become real ANN and full-text
indexes; on a graph engine (Neo4j, Memgraph, FalkorDB) the Cypher runs natively.

## Want it finished, today?

This is the raw library. In the JVM world, the [Embabel](https://github.com/embabel) stack
layers agents and reasoning directly on top of this:

- **[embabel-agent-rag-graph](https://github.com/embabel/embabel-agent-rag-graph)** — RAG over a
  Drivine-backed graph.
- **[dice](https://github.com/embabel/dice)** — knowledge-graph construction and reasoning with a
  proposition-based architecture.

And if you want the whole thing — finished, running, batteries included — that's **Embabel
Worlds**.
