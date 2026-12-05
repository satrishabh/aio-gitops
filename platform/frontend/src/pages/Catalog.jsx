import { useEffect, useMemo, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { api } from '../api.js'
import Badge from '../components/Badge.jsx'
import Icon from '../components/Icon.jsx'
import { Empty, PageHead, SkeletonTable, ago } from '../components/ui.jsx'
import { Stale, useAction, usePoll } from '../hooks.jsx'

// Display order and labels of the kinds (docs/SYSTEM-CATALOG.md); colours tell kinds apart in the graph, the label always says it.
const KINDS = [
  ['system', 'Systems', 'grid', 'var(--accent)'],
  ['component', 'Components', 'box', 'var(--blue)'],
  ['resource', 'Resources', 'server', 'var(--green)'],
  ['external', 'External services', 'cloud', 'var(--orange)'],
  ['hostname', 'Hostnames', 'globe', 'var(--amber)'],
  ['environment', 'Environments', 'layers', 'var(--muted)'],
  ['cluster', 'Clusters', 'server', 'var(--muted)'],
  ['tenant', 'Tenants', 'lock', 'var(--red)'],
  ['group', 'Owners', 'user', 'var(--muted)'],
]
const KIND = Object.fromEntries(KINDS.map(([id, label, icon, color]) => [id, { label, icon, color }]))
const INVERSE = {
  ownedBy: 'owns', partOf: 'hasPart', dependsOn: 'dependencyOf', runsOn: 'hosts', deployedTo: 'hostsDeploymentOf',
  routesTo: 'servedAt', belongsTo: 'hasMember', backsUpTo: 'holdsBackupsOf', managedBy: 'manages',
}
const WORDS = {
  ownedBy: 'Owned by', owns: 'Owns', partOf: 'Part of', hasPart: 'Has part', dependsOn: 'Depends on', dependencyOf: 'Needed by',
  runsOn: 'Runs on', hosts: 'Hosts', deployedTo: 'Deployed to', hostsDeploymentOf: 'Runs deployments of', routesTo: 'Routes to',
  servedAt: 'Served at', belongsTo: 'Tenant', hasMember: 'Members', backsUpTo: 'Backed up to', holdsBackupsOf: 'Holds backups of',
  managedBy: 'Managed by', manages: 'Manages',
}
const LIFECYCLE = { production: 'green', experimental: 'blue', deprecated: 'red' }
const nameOf = ref => ref.slice(ref.indexOf(':') + 1)
const kindOf = ref => ref.slice(0, ref.indexOf(':'))

export default function Catalog() {
  const { data, error, stale, refresh } = usePoll(() => api('/api/catalog'), 60000)
  const [params, setParams] = useSearchParams()
  const selected = params.get('ref') || ''
  const [query, setQuery] = useState('')
  const [kind, setKind] = useState('')
  const { busy, run } = useAction(refresh)

  const byRef = useMemo(() => Object.fromEntries((data?.entities || []).map(e => [e.ref, e])), [data])
  const counts = useMemo(() => (data?.entities || []).reduce((m, e) => ({ ...m, [e.kind]: (m[e.kind] || 0) + 1 }), {}), [data])
  const list = useMemo(() => {
    const q = query.trim().toLowerCase()
    return (data?.entities || []).filter(e => (!kind || e.kind === kind) && (!q || [e.ref, e.title, e.type, e.description]
      .some(v => v && v.toLowerCase().includes(q))))
  }, [data, query, kind])
  const select = ref => setParams(ref ? { ref } : {}, { replace: false })

  useEffect(() => {
    if (!selected && data?.entities?.length) {
      const first = data.entities.find(e => e.kind === 'system') || data.entities[0]
      setParams({ ref: first.ref }, { replace: true })
    }
  }, [data, selected, setParams])

  const errors = (data?.problems || []).filter(p => p.severity === 'error')
  const warnings = (data?.problems || []).filter(p => p.severity !== 'error')

  return (
    <div className="catalog-page">
      <PageHead title="System catalog"
        sub="Every system, app, resource and outside service, who owns it, and what depends on what. Apps onboarded in AIO appear automatically; the rest is described in catalog/ in the GitOps repo.">
        {data?.admin && <button type="button" className="btn ghost small" disabled={busy === 'reload'}
          onClick={() => run('reload', () => api('/api/catalog/refresh', { method: 'POST' }), r => `Reloaded: ${r.entities} entities`)}>
          <Icon name="refresh" size={15} /> Reload
        </button>}
      </PageHead>
      <Stale stale={stale} error={error} onRetry={refresh} />
      {!data ? <SkeletonTable rows={8} cols={3} label="Loading catalog" /> : data.entities.length === 0 ? (
        <div className="card"><Empty icon="grid" title="Nothing in the catalog yet">Onboard a project, or add files under catalog/ in the GitOps repo.</Empty></div>
      ) : (
        <>
          {(errors.length > 0 || (data.admin && warnings.length > 0)) && (
            <details className={`card catalog-problems ${errors.length ? 'bad' : ''}`}>
              <summary>
                <Icon name="alert" size={16} /> {errors.length ? `${errors.length} error${errors.length > 1 ? 's' : ''}` : ''}
                {errors.length && warnings.length ? ', ' : ''}{warnings.length ? `${warnings.length} warning${warnings.length > 1 ? 's' : ''}` : ''} in the catalog
              </summary>
              <ul>{[...errors, ...warnings].map((p, i) => <li key={i}><Badge tone={p.severity === 'error' ? 'red' : 'amber'} label={p.severity} /> <code>{p.where}</code> {p.message}</li>)}</ul>
            </details>
          )}
          <div className="catalog-layout">
            <section className="card catalog-list" aria-label="Catalog entities">
              <label className="catalog-search">
                <Icon name="search" size={15} />
                <input type="search" placeholder="Search name, type, description" value={query} onChange={e => setQuery(e.target.value)} aria-label="Search the catalog" />
              </label>
              <div className="catalog-kinds" role="group" aria-label="Filter by kind">
                <button type="button" className={`chip ${kind === '' ? 'active' : ''}`} aria-pressed={kind === ''} onClick={() => setKind('')}>All {data.entities.length}</button>
                {KINDS.filter(([id]) => counts[id]).map(([id, label]) => (
                  <button key={id} type="button" className={`chip ${kind === id ? 'active' : ''}`} aria-pressed={kind === id} onClick={() => setKind(kind === id ? '' : id)}>
                    {label} {counts[id]}
                  </button>
                ))}
              </div>
              {KINDS.map(([id, label, icon]) => {
                const items = list.filter(e => e.kind === id)
                if (!items.length) return null
                return (
                  <div key={id} className="catalog-group">
                    <h3><Icon name={icon} size={14} /> {label}</h3>
                    <ul>
                      {items.map(e => (
                        <li key={e.ref}>
                          <button type="button" className={`catalog-item ${e.ref === selected ? 'on' : ''}`} aria-current={e.ref === selected ? 'true' : undefined} onClick={() => select(e.ref)}>
                            <span className="ci-title">{e.title || e.name}</span>
                            <span className="ci-meta">{e.type || e.kind}{e.lifecycle && e.lifecycle !== 'production' ? ` · ${e.lifecycle}` : ''}</span>
                          </button>
                        </li>
                      ))}
                    </ul>
                  </div>
                )
              })}
              {list.length === 0 && <Empty compact icon="search" title="No matches" />}
            </section>
            {selected && byRef[selected] ? <Detail key={selected} entity={byRef[selected]} byRef={byRef} relations={data.relations} onSelect={select} />
              : <section className="card"><Empty icon="grid" title="Pick an entity" /></section>}
          </div>
          <p className="catalog-foot">Built {ago(data.builtAt)} · {data.entities.length} entities · {data.relations.length} relations</p>
        </>
      )}
    </div>
  )
}

function Detail({ entity: e, byRef, relations, onSelect }) {
  const out = relations.filter(r => r.source === e.ref)
  const inc = relations.filter(r => r.target === e.ref)
  const groups = {}
  out.forEach(r => (groups[r.type] ||= []).push(r.target))
  inc.forEach(r => (groups[INVERSE[r.type] || r.type] ||= []).push(r.source))
  const [impact, setImpact] = useState(null)
  const [impactError, setImpactError] = useState('')
  const loadImpact = async () => {
    setImpactError('')
    try { setImpact(await api(`/api/catalog/impact?ref=${encodeURIComponent(e.ref)}`)) } catch (err) { setImpactError(err.message) }
  }
  const attrs = Object.entries(e.attributes || {})
  const k = KIND[e.kind] || {}
  return (
    <section className="card catalog-detail" aria-labelledby="catalog-detail-h">
      <div className="cd-head">
        <span className="cd-kind" style={{ '--kind': k.color }}><Icon name={k.icon || 'box'} size={18} /></span>
        <div>
          <h2 id="catalog-detail-h">{e.title || e.name}</h2>
          <code className="cd-ref">{e.ref}</code>
        </div>
      </div>
      <div className="cd-tags">
        <Badge tone="gray" label={k.label?.replace(/s$/, '') || e.kind} />
        {e.type && <Badge tone="blue" label={e.type} />}
        {e.lifecycle && <Badge tone={LIFECYCLE[e.lifecycle] || 'gray'} label={e.lifecycle} />}
        {(e.sources || []).map(s => <Badge key={s} tone="gray" quiet label={s === 'aio' ? 'from AIO' : s} title={s === 'aio' ? 'Derived from AIO records' : 'Declared in the GitOps repo'} />)}
      </div>
      {e.description && <p className="cd-desc">{e.description}</p>}
      {e.links?.length > 0 && <p className="cd-links">{e.links.map(l => <a key={l.url} href={l.url} target="_blank" rel="noreferrer">{l.title} <Icon name="external" size={13} /></a>)}</p>}

      <Neighbourhood entity={e} out={out} inc={inc} byRef={byRef} onSelect={onSelect} />

      {Object.keys(groups).length > 0 && (
        <dl className="cd-rel">
          {Object.entries(groups).map(([type, refs]) => (
            <div key={type}>
              <dt>{WORDS[type] || type}</dt>
              <dd>{refs.map(ref => <RefLink key={ref} refId={ref} byRef={byRef} onSelect={onSelect} />)}</dd>
            </div>
          ))}
        </dl>
      )}

      {attrs.length > 0 && (
        <table className="cd-attrs">
          <caption>Details</caption>
          <tbody>{attrs.map(([key, v]) => <tr key={key}><th scope="row">{key}</th><td>{Array.isArray(v) ? v.join(', ') : String(v)}</td></tr>)}</tbody>
        </table>
      )}

      <div className="cd-impact">
        <button type="button" className="btn small" onClick={loadImpact}><Icon name="activity" size={15} /> What breaks if this fails?</button>
        {impactError && <p className="catalog-error" role="alert">{impactError}</p>}
        {impact && (impact.affected.length === 0 ? <p className="muted">Nothing else in the catalog depends on it.</p> : (
          <ol>
            {impact.affected.map(a => (
              <li key={a.ref}>
                <RefLink refId={a.ref} byRef={byRef} onSelect={onSelect} />
                <span className="muted"> via {a.path.slice(1, -1).map(nameOf).join(' → ') || 'direct'}</span>
              </li>
            ))}
          </ol>
        ))}
      </div>
    </section>
  )
}

function RefLink({ refId, byRef, onSelect }) {
  const e = byRef[refId]
  const k = KIND[kindOf(refId)] || {}
  return (
    <button type="button" className="ref-link" onClick={() => onSelect(refId)} title={refId}>
      <span className="dot" style={{ background: k.color }} aria-hidden="true" />{e?.title || nameOf(refId)}
      <span className="sr-only"> ({kindOf(refId)})</span>
    </button>
  )
}

/** The selected entity in the middle, what it points to on the right and what points to it on the left. */
function Neighbourhood({ entity, out, inc, byRef, onSelect }) {
  const left = [...new Set(inc.map(r => r.source))].slice(0, 12)
  const right = [...new Set(out.map(r => r.target))].slice(0, 12)
  if (!left.length && !right.length) return null
  const rows = Math.max(left.length, right.length, 1)
  const H = Math.max(120, rows * 34 + 20), W = 640, cx = W / 2, cy = H / 2
  const y = (i, n) => (H - n * 34) / 2 + i * 34 + 17
  const label = ref => { const t = byRef[ref]?.title || nameOf(ref); return t.length > 26 ? `${t.slice(0, 25)}…` : t }
  const node = (ref, x, yy, anchor) => (
    <g key={`${anchor}-${ref}`} className="nb-node" role="button" tabIndex={0} aria-label={`${byRef[ref]?.title || nameOf(ref)} (${kindOf(ref)})`}
      onClick={() => onSelect(ref)} onKeyDown={ev => { if (ev.key === 'Enter' || ev.key === ' ') { ev.preventDefault(); onSelect(ref) } }}>
      <circle cx={x} cy={yy} r="6" fill={KIND[kindOf(ref)]?.color || 'var(--muted)'} />
      <text x={anchor === 'end' ? x - 12 : x + 12} y={yy + 4} textAnchor={anchor}>{label(ref)}</text>
    </g>
  )
  return (
    <figure className="cd-graph">
      <svg viewBox={`0 0 ${W} ${H}`} role="group" aria-label={`Relations of ${entity.title || entity.name}`}>
        {left.map((r, i) => <line key={`l${r}`} x1={200} y1={y(i, left.length)} x2={cx} y2={cy} className="nb-edge" />)}
        {right.map((r, i) => <line key={`r${r}`} x1={cx} y1={cy} x2={W - 200} y2={y(i, right.length)} className="nb-edge" />)}
        {left.map((r, i) => node(r, 200, y(i, left.length), 'end'))}
        {right.map((r, i) => node(r, W - 200, y(i, right.length), 'start'))}
        <circle cx={cx} cy={cy} r="11" fill={KIND[entity.kind]?.color || 'var(--accent)'} className="nb-center" />
      </svg>
      <figcaption>Left: what links to it. Right: what it links to. Select a node to open it.</figcaption>
    </figure>
  )
}
