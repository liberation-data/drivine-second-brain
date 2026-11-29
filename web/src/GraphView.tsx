import type { Fact, Found, Graph, Inferred } from './api'

const COLUMNS = ['Person', 'Project', 'Tool', 'Event']
const W = 640
const MIN_H = 250
const ROW_H = 40
const NODE_W = 104
const NODE_H = 30
const NAME_CHARS = 14
/** Smaller than this its names can't be read: the pane scrolls instead. */
const MIN_SCALE = 0.75

/**
 * The graph, drawn: a column for each kind of entity, the facts as lines, and what a rule infers as a dashed one. The
 * facts an inference rests on are lit, or with none, the ones that start or end where the question did.
 */
export function GraphView({ graph, found }: { graph: Graph; found?: Found }) {
  const kinds = [...COLUMNS.filter((k) => graph.entities.some((e) => e.kind === k)), ...new Set(graph.entities.map((e) => e.kind).filter((k) => !COLUMNS.includes(k)))]
  // Taller for a long column, or its entities would lie over each other.
  const rows = Math.max(0, ...kinds.map((k) => graph.entities.filter((e) => e.kind === k).length))
  const H = Math.max(MIN_H, rows * ROW_H + 40)
  const at = new Map<string, { x: number; y: number }>()
  kinds.forEach((kind, c) => {
    const column = graph.entities.filter((e) => e.kind === kind)
    column.forEach((e, r) => at.set(e.id, { x: ((c + 0.5) * W) / kinds.length, y: 30 + ((r + 0.5) * (H - 40)) / column.length }))
  })
  const inferred = found?.inferred ?? []
  const seeds = new Set(found?.seeds.map((s) => s.id))
  const key = (f: Fact) => `${f.fromId} ${f.rel} ${f.toId}`
  const lit = new Set(inferred.length
    ? inferred.flatMap((i) => i.because.map(key))
    : graph.facts.filter((f) => seeds.has(f.fromId) || seeds.has(f.toId)).map(key))
  const ends = new Set(graph.facts.filter((f) => lit.has(key(f))).flatMap((f) => [f.fromId, f.toId]))
  /** A fact's line, and the middle of it, where its name goes. */
  const line = (f: Fact): { d: string; x: number; y: number } | undefined => {
    const a = at.get(f.fromId)
    const b = at.get(f.toId)
    if (!a || !b) return undefined
    // A line that skips a column goes round what's in it, or it would look like a line to that.
    const skips = Math.abs(a.x - b.x) > (1.5 * W) / kinds.length
    // Further round for each column skipped, but its middle, halfway to the control point, stays in the picture.
    const mid = (a.y + b.y) / 2
    const round = 90 * (Math.round((Math.abs(a.x - b.x) * kinds.length) / W) - 1)
    const bend = a.y < (H + 20) / 2 ? Math.max(a.y - round, 44 - mid) : Math.min(a.y + round, 2 * (H - 4) - mid)
    const x = (a.x + b.x) / 2
    return skips ? { d: `M${a.x},${a.y} Q${x},${bend} ${b.x},${b.y}`, x, y: (mid + bend) / 2 } : { d: `M${a.x},${a.y} L${b.x},${b.y}`, x, y: mid }
  }
  return (
    <svg className={`graph${lit.size ? ' asked' : ''}`} style={{ minWidth: W * MIN_SCALE, minHeight: H * MIN_SCALE }} viewBox={`0 0 ${W} ${H}`} role="img" aria-label={describe(graph, inferred)}>
      {kinds.map((k, c) => <text key={k} className="kind" x={((c + 0.5) * W) / kinds.length} y={14}>{k}</text>)}
      {graph.facts.filter((f) => !lit.has(key(f))).map((f) => <path key={key(f)} className="edge" d={line(f)?.d} />)}
      {graph.facts.filter((f) => lit.has(key(f))).map((f) => <path key={key(f)} className="edge lit" d={line(f)?.d} />)}
      {inferred.map((i) => <InferredLine key={`${i.fromId} ${i.toId}`} from={at.get(i.fromId)} to={at.get(i.toId)} label={words(i.rel)} />)}
      {graph.facts.filter((f) => lit.has(key(f))).map((f) => {
        const drawn = line(f)
        // Just above it, but not up among the columns' names.
        return drawn && <text key={key(f)} className="rel" x={drawn.x} y={Math.max(drawn.y - 5, 26)}>{words(f.rel)}</text>
      })}
      {graph.entities.map((e) => {
        const p = at.get(e.id)!
        return (
          <g key={e.id} className={`node ${e.kind.toLowerCase()}${seeds.has(e.id) ? ' seed' : ''}${ends.has(e.id) ? ' lit' : ''}`} transform={`translate(${p.x - NODE_W / 2},${p.y - NODE_H / 2})`}>
            <rect width={NODE_W} height={NODE_H} rx={8} />
            <text x={NODE_W / 2} y={NODE_H / 2 + 4}>{e.name.length > NAME_CHARS ? `${e.name.slice(0, NAME_CHARS - 1)}…` : e.name}<title>{e.name}</title></text>
          </g>
        )
      })}
    </svg>
  )
}

/** Bowed, so it doesn't lie along a stated fact between the same two. */
function InferredLine({ from, to, label }: { label: string; from?: { x: number; y: number }; to?: { x: number; y: number } }) {
  if (!from || !to) return null
  const x = (from.x + to.x) / 2
  const y = (from.y + to.y) / 2 + 46
  return (
    <>
      <path className="edge inferred" d={`M${from.x},${from.y} Q${x},${y} ${to.x},${to.y}`} />
      <text className="rel" x={x - 4} y={(from.y + to.y) / 4 + y / 2 + 4}>{label}</text>
    </>
  )
}

export const words = (rel: string) => rel.toLowerCase().replace(/_/g, ' ')

const describe = (graph: Graph, inferred: readonly Inferred[]) =>
  `${graph.entities.length} entities and ${graph.facts.length} facts between them.${inferred.map((i) => ` Inferred: ${i.from} ${words(i.rel)} ${i.to}.`).join('')}`
