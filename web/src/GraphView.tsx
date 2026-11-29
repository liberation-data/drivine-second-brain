import type { Fact, Found, Graph, Inferred } from './api'

const COLUMNS = ['Person', 'Project', 'Tool', 'Event']
const W = 640
const H = 250
const NODE_W = 104
const NODE_H = 30

/**
 * The graph, drawn: a column for each kind of entity, the facts as lines, and what a rule infers as a dashed one. The
 * facts an inference rests on are lit, or with none, the ones that start or end where the question did.
 */
export function GraphView({ graph, found }: { graph: Graph; found?: Found }) {
  const kinds = [...COLUMNS.filter((k) => graph.entities.some((e) => e.kind === k)), ...new Set(graph.entities.map((e) => e.kind).filter((k) => !COLUMNS.includes(k)))]
  const at = new Map<string, { x: number; y: number }>()
  kinds.forEach((kind, c) => {
    const column = graph.entities.filter((e) => e.kind === kind)
    column.forEach((e, r) => at.set(e.name, { x: ((c + 0.5) * W) / kinds.length, y: 30 + ((r + 0.5) * (H - 40)) / column.length }))
  })
  const inferred = found?.inferred ?? []
  const seeds = new Set(found?.seeds.map((s) => s.name))
  const key = (f: Fact) => `${f.from} ${f.rel} ${f.to}`
  const lit = new Set(inferred.length
    ? inferred.flatMap((i) => i.because.map(key))
    : graph.facts.filter((f) => seeds.has(f.from) || seeds.has(f.to)).map(key))
  const ends = new Set(graph.facts.filter((f) => lit.has(key(f))).flatMap((f) => [f.from, f.to]))
  const line = (f: Fact) => {
    const a = at.get(f.from)
    const b = at.get(f.to)
    if (!a || !b) return ''
    // A line that skips a column goes round what's in it, or it would look like a line to that.
    const skips = Math.abs(a.x - b.x) > (1.5 * W) / kinds.length
    const round = a.y < (H + 20) / 2 ? -60 : 60
    return skips ? `M${a.x},${a.y} Q${(a.x + b.x) / 2},${a.y + round} ${b.x},${b.y}` : `M${a.x},${a.y} L${b.x},${b.y}`
  }
  return (
    <svg className={`graph${lit.size ? ' asked' : ''}`} viewBox={`0 0 ${W} ${H}`} role="img" aria-label={describe(graph, inferred)}>
      {kinds.map((k, c) => <text key={k} className="kind" x={((c + 0.5) * W) / kinds.length} y={14}>{k}</text>)}
      {graph.facts.filter((f) => !lit.has(key(f))).map((f) => <path key={key(f)} className="edge" d={line(f)} />)}
      {graph.facts.filter((f) => lit.has(key(f))).map((f) => <path key={key(f)} className="edge lit" d={line(f)} />)}
      {inferred.map((i) => <InferredLine key={`${i.from} ${i.to}`} from={at.get(i.from)} to={at.get(i.to)} label={words(i.rel)} />)}
      {graph.facts.filter((f) => lit.has(key(f))).map((f) => {
        const a = at.get(f.from)
        const b = at.get(f.to)
        return a && b && <text key={key(f)} className="rel" x={(a.x + b.x) / 2} y={(a.y + b.y) / 2 - 5}>{words(f.rel)}</text>
      })}
      {graph.entities.map((e) => {
        const p = at.get(e.name)!
        return (
          <g key={e.id} className={`node ${e.kind.toLowerCase()}${seeds.has(e.name) ? ' seed' : ''}${ends.has(e.name) ? ' lit' : ''}`} transform={`translate(${p.x - NODE_W / 2},${p.y - NODE_H / 2})`}>
            <rect width={NODE_W} height={NODE_H} rx={8} />
            <text x={NODE_W / 2} y={NODE_H / 2 + 4}>{e.name}</text>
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
