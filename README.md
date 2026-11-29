# A second brain in one file

Build a personal knowledge graph — a "second brain" — from a folder of plain notes, and ask
questions that come back **with their sources**. Graph, full-text (BM25) and vector search all
live in **one SQLite file**. No server. No vector database. No separate search cluster.

It follows the recipe in [Knowledge graph construction with
Claude](https://platform.claude.com/cookbook/capabilities-knowledge-graph-guide) (Anthropic's Claude Cookbook, March 2026):

```
documents  →  entities  →  resolve duplicates  →  relationships  →  graph  →  sourced answer
```

…and it's a few hundred lines of Kotlin on [Drivine](https://drivine.org) (`drivine4j`). The same
model and the same Cypher move to Postgres, Oracle or a graph engine by changing **one line** —
the connection.

## Run it

```bash
./gradlew run
```

No API keys, no network, no model download — it runs fully offline and the same way every time.
It reads the notes in [`docs/`](docs/), builds `brain.db` in the project root, and prints each
step followed by a sourced answer.

Requires a JDK (21+). The only dependencies are `drivine4j` and the JDBC drivers (SQLite's
here, and Postgres's and Oracle's for [when you outgrow the file](#scale-without-a-rewrite)).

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
`SecondBrain` creates the indexes they declare when it starts.

## What's real, and what you'd swap for production

This repo is honest about its moving parts so you can see exactly where Drivine ends and your
models begin:

- **The storage, resolve and retrieval are real Drivine.** `saveAll`, `loadNearest` (exact cosine
  KNN), `loadMatching` (BM25), `edges.relate`, and Cypher compiled to SQL — all running on one
  SQLite file. On SQLite the vector and full-text searches are **exact brute force**, not an ANN
  index: perfect for a personal corpus. On Postgres (pgvector) or Oracle the same annotations make
  a real ANN index and a full-text index.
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

Needs JDK 22+ (fornax4j's native engine), on Linux x86_64 or an Apple-silicon Mac, and the model.

### Get the models

The models are open weights, pulled once into the Hugging Face cache; after that everything here runs
offline. Install the [Fornax CLI](https://fornax4j.org/docs/guides/cli/) and pull them:

```bash
curl -fsSL https://fornax4j.org/install.sh | sh    # or read it first: curl -fsSLO, then less
fornax pull Qwen/Qwen3-Embedding-0.6B-GGUF:Q8_0    # ~600 MB, the embedder
fornax pull qwen3-4b                               # ~2.5 GB, writes the app's answers
```

Or use [JBang](https://www.jbang.dev), which runs Java tools straight from Maven Central, with nothing
to build and no Java needed up front:

```bash
jbang fornax@liberation-data/fornax pull Qwen/Qwen3-Embedding-0.6B-GGUF:Q8_0
jbang fornax@liberation-data/fornax pull qwen3-4b
```

If you have the `hf` CLI, it shares the same cache, so a model it downloaded is found too.

Now the whole second brain — embeddings, graph,
full-text and vector search — runs locally end to end, and still in one SQLite file. The rest of
the pipeline is byte-for-byte the same; only the `Embedder` changed.

## The app

The same second brain with a page to ask it questions: your notes on one side, an answer with its
sources on the other, each source a click away from the note it came from, and the graph drawn above. Needs what `runFornax`
needs, and [both models](#get-the-models).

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
4. One Cypher rule infers what no note says: a project that reuses a tool depends on the people who work
   on the project using it. It is worked out when you ask, never saved, and shown with the facts it rests on.
5. A local model, Qwen3 4B Instruct through fornax4j, writes the answer from those facts and notes
   alone, and cites them. Nothing leaves your machine.

**Try this.** Ask "Whose work does Beacon depend on?" No note says: Beacon's never mentions Ada, and the
notes about Ada never mention Beacon. The graph joins them, because resolution made "Sensor-X" in Atlas's
notes and "Sensor X" in Beacon's one thing: Beacon reuses it, Atlas uses it, and Ada works on Atlas. Then
switch **Merge Sensor-X and Sensor X** off, and ask again. ("Works on" here means named in the same note,
which is as much as the sample extractor can tell.)

The page is [desk](https://github.com/liberation-data/desk), from `web/`, built into
`src/app/resources/web` (committed, so running the app needs no Node). To change it: `cd web`,
`npm install`, then `npm run dev` with `./gradlew app --args="--no-open"` running, and
`npm run build` to rebuild what ships.

**To try your own notes,** put Markdown files in `docs/`. The sample extractor only knows the sample
notes' patterns (it is rules, not a model: Ada and Ravi, "Project X", "Sensor X", "design review"), so
your notes will be found by full-text search, but the rest of their entities won't be in the graph until
you write an `Extractor` for them. An answer is written from what fits the model's context, so a long
note is cut. The app rebuilds `brain.db`, so run one at a time, and not `run` or `runFornax` beside it.
Connecting live systems, deciding who can see what, and agents that act on what they find are the
rest of the way to production — which is what [Embabel Worlds](https://worlds.embabel.com) is.

## Scale without a rewrite

When the file isn't enough, change the connection — not the code:

```kotlin
"brain" to ConnectionProperties(
    type = DatabaseType.SQLITE,          // → POSTGRES / ORACLE / NEO4J (+ host & credentials)
    databaseName = dbFile.toString(),
)
```

The fragments, the `@VectorIndex`/`@FullTextIndex` annotations and every Cypher query run
unchanged. On Postgres (with pgvector) and Oracle the brute-force searches become real ANN and
full-text indexes, created when the app starts; on a graph engine (Neo4j, Memgraph, FalkorDB) the
Cypher runs natively. Full-text ranking on Oracle and the graph engines is the engine's own, so notes
that score close to each other may come back in another order. Start with an empty database, and with
a new one when you change the embedder: the vector index holds vectors of one length, and stays when
the nodes are deleted.

## Want it finished, today?

This is the raw library. In the JVM world, the [Embabel](https://github.com/embabel) stack
layers agents and reasoning directly on top of this:

- **[embabel-agent-rag-graph](https://github.com/embabel/embabel-agent-rag-graph)** — RAG over a
  Drivine-backed graph.
- **[dice](https://github.com/embabel/dice)** — knowledge-graph construction and reasoning with a
  proposition-based architecture.

And if you want the whole thing — finished, running, batteries included — that's **Embabel
Worlds**.
