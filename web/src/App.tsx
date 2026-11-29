import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { createDesk } from '@liberation-data/desk'
import {
  Button,
  Composer,
  Desktop,
  DeskShell,
  Disclosure,
  Loading,
  MenuBar,
  menuAction,
  Page,
  Pane,
  PaneHeader,
  Sidebar,
  Split,
  Thread,
  Toggle,
} from '@liberation-data/desk/react'
import type { Message } from '@liberation-data/desk/react'
import { ask, loadGraphs, loadNotes } from './api'
import { GraphView, words } from './GraphView'
import type { Entity, Found, Graphs, Note, Notes } from './api'

/** One window: the notes on one side, asking on the other. */
const desk = createDesk()
desk.open('brain')

const SUGGESTIONS = [
  'What telemetry does Atlas use, and where was that decided?',
  'Who leads Beacon, and what does it depend on?',
  'Whose work does Beacon depend on?',
]

export function App() {
  const menus = [
    {
      id: 'app',
      label: 'Second brain',
      emphasis: true,
      items: [
        menuAction('About Drivine', () => window.open('https://drivine.org', '_blank')),
        menuAction('The real thing: Embabel Worlds', () => window.open('https://worlds.embabel.com', '_blank')),
      ],
    },
  ]
  return (
    <DeskShell desk={desk}>
      <div className="shell">
        <MenuBar menus={menus} />
        <main className="screen">
          <Desktop title={title} note={note} renderWindow={renderWindow} empty={<div className="closed"><Button onClick={() => desk.open('brain')}>Open the second brain</Button></div>} />
        </main>
      </div>
    </DeskShell>
  )
}

const title = () => 'Second brain'
const note = () => 'brain.db'
const renderWindow = (id: string) => (id === 'brain' ? <Brain /> : null)

function Brain() {
  const [notes, setNotes] = useState<Notes | null>(null)
  const [failed, setFailed] = useState<string | null>(null)
  const [selected, setSelected] = useState<string>('')
  useEffect(() => {
    loadNotes().then((n) => { setNotes(n); setSelected(n.notes[0]?.id ?? '') }, (e: Error) => setFailed(e.message))
  }, [])
  if (failed) return <Pane padded><p className="desk-text-body">{failed}. Is <code>./gradlew app</code> still running?</p></Pane>
  if (!notes) return <Loading label="Opening the brain" />
  return (
    <Split side={<NotesPane notes={notes.notes} selected={selected} onSelect={setSelected} />} size={380} max="45%" remember="second-brain.notes" label="Resize notes">
      <AskPane answers={notes.answers} notes={notes.notes} onCite={setSelected} />
    </Split>
  )
}

function NotesPane({ notes, selected, onSelect }: { notes: readonly Note[]; selected: string; onSelect: (id: string) => void }) {
  const shown = notes.find((n) => n.id === selected)
  const entities = new Set(notes.flatMap((n) => n.entities.map((e) => e.name))).size
  return (
    <Pane
      header={<PaneHeader title="Notes" />}
      footer={<p className="footnote desk-text-caption desk-text-muted">{notes.length} notes · {entities} entities · one SQLite file</p>}
    >
      {/* The list and the note scroll apart, so a cited note shows however long the list is, from its start. */}
      <div className="notes">
        <Sidebar label="Notes" value={selected} onChange={onSelect} sections={[{ id: 'notes', items: notes.map((n) => ({ id: n.id, label: n.title })) }]} />
        {shown && (
          <Pane key={shown.id} label={shown.title}>
            <Page label={shown.title}>
              <p className="file desk-text-caption desk-text-muted">docs/{shown.id}</p>
              <NoteText note={shown} />
            </Page>
          </Pane>
        )}
      </div>
    </Pane>
  )
}

interface Turn {
  readonly id: string
  readonly question: string
  /** Asked of the graph with the duplicate merged, or without. */
  readonly resolved: boolean
  found?: Found
  answer: string
  done: boolean
  error?: string
}

function AskPane({ answers, notes, onCite }: { answers: boolean; notes: readonly Note[]; onCite: (id: string) => void }) {
  const [draft, setDraft] = useState('')
  const [graphs, setGraphs] = useState<Graphs | null>(null)
  const [resolved, setResolved] = useState(true)
  useEffect(() => { loadGraphs().then(setGraphs, () => setGraphs(null)) }, [])
  const [turns, setTurns] = useState<Turn[]>([])
  const running = useRef<AbortController | null>(null)
  // Closing the window stops the answer being written to it.
  useEffect(() => () => running.current?.abort(), [])
  const busy = turns.some((t) => !t.done)

  // The thread follows new messages only; an answer grows inside one. Follow it too, while the reader is at the end.
  const thread = useRef<HTMLDivElement>(null)
  const atEnd = useRef(true)
  useLayoutEffect(() => {
    const el = thread.current?.querySelector('.desk-thread-scroll')
    if (el && atEnd.current) el.scrollTop = el.scrollHeight
  }, [turns])
  const onScroll = () => {
    const el = thread.current?.querySelector('.desk-thread-scroll')
    if (el) atEnd.current = el.scrollHeight - el.scrollTop - el.clientHeight < 32
  }

  // A suggestion goes when it is pressed, and Stop turns into a disabled Send: the keyboard goes on in the composer.
  const composer = useRef<HTMLDivElement>(null)
  const toComposer = () => composer.current?.querySelector('textarea')?.focus()

  const submit = (question: string) => {
    if (!question || busy) return
    setDraft('')
    const id = String(Date.now())
    const update = (change: Partial<Turn>) => setTurns((all) => all.map((t) => (t.id === id ? { ...t, ...change } : t)))
    const append = (text: string) => setTurns((all) => all.map((t) => (t.id === id ? { ...t, answer: t.answer + text } : t)))
    setTurns((all) => [...all, { id, question, resolved, answer: '', done: false }])
    const controller = new AbortController()
    running.current = controller
    ask(question, resolved, {
      found: (found) => update({ found }),
      token: append,
      done: () => update({ done: true }),
      error: (message) => update({ done: true, error: message }),
    }, controller.signal).catch((e: Error) => update({ done: true, error: e.name === 'AbortError' ? 'Stopped.' : e.message }))
  }

  const messages: Message[] = turns.flatMap((t) => [
    { id: `${t.id}-q`, from: 'me', body: t.question },
    ...(t.answer || t.done || t.found
      ? [{ id: `${t.id}-a`, from: 'brain', authorName: 'Second brain', body: <Answer turn={t} answers={answers} notes={notes} onCite={onCite} /> }]
      : []),
  ])
  const last = turns.at(-1)
  // What was found is drawn on the graph it was found in, so it goes when the switch changes graphs.
  const drawn = last?.resolved === resolved ? last.found : undefined
  const waiting = busy && !turns.at(-1)?.answer

  const asking = (
    <Pane
      label="Ask"
      header={<PaneHeader title="Ask" />}
      footer={
        <div className="composer" ref={composer}>
          <Composer
            value={draft}
            onChange={setDraft}
            onSubmit={submit}
            label="Question"
            placeholder="Ask about the notes…"
            busy={busy}
            onStop={() => { running.current?.abort(); toComposer() }}
          />
        </div>
      }
    >
      <div className="thread" ref={thread} onScrollCapture={onScroll}>
        <Thread
          messages={messages}
          typing={waiting}
          label="Questions and answers"
          empty={
            <div className="empty">
              <p className="desk-text-body">Ask anything about the {notes.length === 1 ? 'one note' : `${notes.length} notes`}. The answer cites the notes it comes from.</p>
              <div className="suggestions">
                {SUGGESTIONS.map((s) => <Button key={s} onClick={() => { submit(s); toComposer() }}>{s}</Button>)}
              </div>
            </div>
          }
        />
      </div>
    </Pane>
  )
  // Nothing to draw: the notes' entities are whatever the extractor knows, which can be none.
  if (!graphs?.resolved.entities.length) return asking
  const merge = mergeLabel(graphs)
  return (
    <Split
      orientation="vertical"
      size={310}
      max="55%"
      remember="second-brain.graph"
      label="Resize graph"
      side={
        <Pane
          label="Graph"
          header={<PaneHeader title="Graph" actions={merge && <Toggle checked={resolved} onChange={setResolved} label={merge} disabled={busy} />} />}
        >
          <GraphView graph={resolved ? graphs.resolved : graphs.unresolved} found={drawn} />
        </Pane>
      }
    >
      {asking}
    </Split>
  )
}

/** What the switch merges, named when it is one pair of spellings; none, and so no switch, if nothing was merged. */
function mergeLabel({ resolved, unresolved }: Graphs): string | undefined {
  const kept = new Set(resolved.entities.map((e) => e.id))
  const gone = unresolved.entities.filter((e) => !kept.has(e.id))
  if (!gone.length) return undefined
  const spelling = (name: string) => name.toLowerCase().replace(/[\s\-_]+/g, ' ')
  const into = gone.length === 1 ? resolved.entities.find((e) => e.kind === gone[0].kind && spelling(e.name) === spelling(gone[0].name)) : undefined
  return into ? `Merge ${into.name} and ${gone[0].name}` : 'Merge duplicates'
}

/** An answer: its text with each [n] a button that opens that note, the notes it cites, and how retrieval found them. */
function Answer({ turn, answers, notes, onCite }: { turn: Turn; answers: boolean; notes: readonly Note[]; onCite: (id: string) => void }) {
  const [open, setOpen] = useState(!answers)
  const sources = turn.found?.sources ?? []
  const byNumber = new Map(sources.map((s) => [s.n, s]))
  const cited = [...new Set([...turn.answer.matchAll(/\[(\d+)\]/g)].map((m) => Number(m[1])))].filter((n) => byNumber.has(n))
  const cite = (n: number) => { const s = byNumber.get(n); if (s) onCite(s.id) }
  return (
    <div className="answer">
      {turn.answer && (
        <p className="desk-text-body">
          {turn.answer.split(/(\[\d+\])/).map((part, k) => {
            const n = /^\[(\d+)\]$/.exec(part)?.[1]
            return n && byNumber.has(Number(n))
              ? <button key={k} type="button" className="cite" onClick={() => cite(Number(n))} aria-label={`Source ${n}: ${byNumber.get(Number(n))!.title}`}>{n}</button>
              : <span key={k}>{part}</span>
          })}
        </p>
      )}
      {!answers && turn.done && !turn.error && <p className="desk-text-body desk-text-muted">The app was started with --no-llm, so here is what retrieval found, without an answer written from it.</p>}
      {turn.error && <p className="desk-text-body error">{turn.error}</p>}
      {turn.done && cited.length > 0 && (
        <div className="sources">
          {cited.map((n) => (
            <Button key={n} size="small" intent="quiet" onClick={() => cite(n)}>
              <span className="n">{n}</span> {byNumber.get(n)!.title}
            </Button>
          ))}
        </div>
      )}
      {turn.found && (
        <Disclosure label="How it found this" open={open} onOpenChange={setOpen}>
          <HowFound found={turn.found} notes={notes} answers={answers} />
        </Disclosure>
      )}
    </div>
  )
}

function HowFound({ found, notes, answers }: { found: Found; notes: readonly Note[]; answers: boolean }) {
  const numbers = new Map(found.sources.map((s) => [s.id, s.n]))
  return (
    <div className="how desk-text-small">
      <p><strong>Full-text search (BM25)</strong> ranked {found.notes.map((n) => `${n.title} (${n.score.toFixed(2)})`).join(', ') || 'nothing'}.</p>
      <p><strong>The graph walk</strong> started at {found.seeds.length ? `${found.seeds.map((s) => s.name).join(', ')}, ${found.seededBy},` : 'nothing'} and found {found.facts.length} facts:</p>
      <ul className="facts">
        {found.facts.map((f, k) => (
          <li key={k}>
            <code>{f.from} <span className="rel">{f.rel}</span> {f.to}</code>
            {f.sources.length > 0 && <span className="desk-text-muted"> · {f.sources.map((id) => numbers.get(id)).filter(Boolean).map((n) => `[${n}]`).join('')}</span>}
          </li>
        ))}
      </ul>
      {found.inferred.map((i) => (
        <p key={`${i.fromId} ${i.toId}`}>
          <strong>No note says</strong> {i.from} {words(i.rel)} {i.to}. A Cypher rule inferred it: {i.because.map((f) => `${f.from} ${words(f.rel)} ${f.to} ${f.sources.map((id) => numbers.get(id)).filter(Boolean).map((n) => `[${n}]`).join('')}`).join('; ')}.
        </p>
      ))}
      <p className="desk-text-muted">From {notes.length} notes in one SQLite file, through Drivine.{answers && ' The answer is written by Qwen3 4B Instruct, running on this machine.'}</p>
    </div>
  )
}

/** A note's markdown, plainly: paragraphs and list items, bold kept, and each entity it mentions marked. */
function NoteText({ note }: { note: Note }) {
  const body = note.text.split('\n').filter((line, k) => !(k === 0 && line.startsWith('# '))).join('\n').trim()
  return (
    <div className="note">
      {body.split(/\n\s*\n/).map((block, k) => {
        const lines = block.split('\n')
        return lines.every((l) => /^\s*- /.test(l) || /^\s{2,}\S/.test(l))
          ? <ul key={k}>{lines.join('\n').split(/\n(?=\s*- )/).map((item, j) => <li key={j}>{inline(item.replace(/^\s*- /, ''), note.entities)}</li>)}</ul>
          : <p key={k}>{inline(block, note.entities)}</p>
      })}
    </div>
  )
}

function inline(text: string, entities: readonly Entity[]): ReactNode[] {
  return text.split(/(\*\*[^*]+\*\*)/).map((part, k) => {
    const bold = /^\*\*(.*)\*\*$/.exec(part)
    const marked = mark(bold ? bold[1] : part, entities)
    return bold ? <strong key={k}>{marked}</strong> : <span key={k}>{marked}</span>
  })
}

/** Marks each entity's name, however it is spelt with spaces or hyphens ("Sensor X" is Sensor-X). */
function mark(text: string, entities: readonly Entity[]): ReactNode[] {
  if (!entities.length) return [text]
  const pattern = entities
    .map((e) => e.name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&').replace(/[\s-]+/g, '[\\s\\-]+'))
    .sort((a, b) => b.length - a.length)
    .join('|')
  const kinds = entities.map((e) => ({ re: new RegExp(`^${e.name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&').replace(/[\s-]+/g, '[\\s\\-]+')}$`, 'i'), kind: e.kind, name: e.name }))
  return text.split(new RegExp(`(?<![\\p{L}\\p{M}\\p{N}_])(${pattern})(?![\\p{L}\\p{M}\\p{N}_])`, 'giu')).map((part, k) => {
    const hit = k % 2 === 1 ? kinds.find((x) => x.re.test(part)) : undefined
    return hit ? <mark key={k} className={`entity ${hit.kind.toLowerCase()}`} title={`${hit.kind}: ${hit.name}`}>{part}</mark> : part
  })
}
