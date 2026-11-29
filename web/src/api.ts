/** What the app's server (src/app/kotlin/.../App.kt) sends. */

export interface Entity { readonly id: string; readonly name: string; readonly kind: string }
export interface Note { readonly id: string; readonly title: string; readonly text: string; readonly entities: readonly Entity[] }
export interface Notes { readonly answers: boolean; readonly notes: readonly Note[] }

/** The ends have ids too: two entities can share a name. */
export interface Fact { readonly from: string; readonly fromId: string; readonly rel: string; readonly to: string; readonly toId: string; readonly sources: readonly string[] }
/** A fact no note states, and the stated facts a rule drew it from. */
export interface Inferred { readonly from: string; readonly fromId: string; readonly rel: string; readonly to: string; readonly toId: string; readonly because: readonly Fact[] }
export interface Graph { readonly entities: readonly { readonly id: string; readonly name: string; readonly kind: string }[]; readonly facts: readonly Fact[] }
/** The graph with the duplicate merged, and without. */
export interface Graphs { readonly resolved: Graph; readonly unresolved: Graph }
export interface Source { readonly n: number; readonly id: string; readonly title: string }
export interface Found {
  readonly seeds: readonly { readonly id: string; readonly name: string; readonly kind: string }[]
  readonly seededBy: string
  readonly notes: readonly { readonly id: string; readonly title: string; readonly score: number }[]
  readonly facts: readonly Fact[]
  readonly inferred: readonly Inferred[]
  readonly sources: readonly Source[]
}

export async function loadNotes(): Promise<Notes> {
  const response = await fetch('api/notes')
  if (!response.ok) throw new Error(`The notes didn't load (${response.status})`)
  return response.json()
}

export async function loadGraphs(): Promise<Graphs> {
  const response = await fetch('api/graph')
  if (!response.ok) throw new Error(`The graph didn't load (${response.status})`)
  return response.json()
}

export interface AskEvents {
  found(found: Found): void
  token(text: string): void
  done(answer: string | null): void
  error(message: string): void
}

/** Asks, and reads the server-sent events as they come: what retrieval found, the answer token by token, then done. */
export async function ask(question: string, resolved: boolean, on: AskEvents, signal: AbortSignal): Promise<void> {
  const response = await fetch('api/ask', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ question, resolved }),
    signal,
  })
  if (!response.ok || !response.body) throw new Error(`The question wasn't taken (${response.status})`)
  const reader = response.body.pipeThrough(new TextDecoderStream()).getReader()
  let buffer = ''
  let ended = false
  for (;;) {
    const { value, done } = await reader.read()
    if (done) {
      if (!ended) throw new Error('The answer was cut off')
      return
    }
    buffer += value
    let end: number
    while ((end = buffer.indexOf('\n\n')) >= 0) {
      const block = buffer.slice(0, end)
      buffer = buffer.slice(end + 2)
      const event = /^event: (.*)$/m.exec(block)?.[1]
      const data = JSON.parse(/^data: (.*)$/m.exec(block)?.[1] ?? 'null')
      if (event === 'done' || event === 'error') ended = true
      if (event === 'found') on.found(data)
      else if (event === 'token') on.token(data)
      else if (event === 'done') on.done(data.answer)
      else if (event === 'error') on.error(data.message)
    }
  }
}
