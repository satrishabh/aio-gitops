import { Link } from 'react-router-dom'
import { api } from '../api.js'
import { Empty, Skeleton } from './ui.jsx'
import { Stale, usePoll } from '../hooks.jsx'

const at = ref => `/catalog?ref=${encodeURIComponent(ref)}`
const refName = ref => (ref || '').slice(ref.indexOf(':') + 1)

function Ref({ r }) {
  return <Link to={at(r.ref)}>{r.title || refName(r.ref)}</Link>
}

/** Project page: this project's entry in the system catalog: owner, what it needs, and what breaks if it fails. */
export default function CatalogTab({ id }) {
  const { data, error, stale, refresh } = usePoll(() => api(`/api/catalog/project/${id}`), 60000, [id])
  if (!data) return <div className="card"><Stale stale={stale} error={error} onRetry={refresh} /><Skeleton h={160} bare /></div>
  if (!data.found) {
    return <div className="card"><Empty icon="compass" title="Not in the catalog yet" compact>
      The catalog is rebuilt when projects change. Reload this tab in a moment.</Empty></div>
  }
  const byKind = data.affected.reduce((m, a) => ({ ...m, [a.kind]: (m[a.kind] || 0) + 1 }), {})
  return (
    <>
      <Stale stale={stale} error={error} onRetry={refresh} />
      <div className="card">
        <div className="card-head"><h3>Catalog entry</h3><Link className="btn small" to={at(data.ref)}>Open in catalog</Link></div>
        <dl className="catalog-facts">
          <dt>Owner</dt><dd>{data.owner ? <Link to={at(data.owner)}>{refName(data.owner)}</Link> : <span className="badge amber">not set</span>}</dd>
          <dt>System</dt><dd>{data.system ? <Link to={at(data.system)}>{refName(data.system)}</Link> : <span className="muted">—</span>}</dd>
          <dt>Tenant</dt><dd>{data.tenant ? refName(data.tenant) : <span className="muted">shared</span>}</dd>
          <dt>Lifecycle</dt><dd>{data.lifecycle || <span className="muted">—</span>}</dd>
        </dl>
        {data.suggestion && (
          <div className="catalog-suggestion">
            <p>Nobody has described this project in <code>catalog/</code> yet, so it has no owner or system. Add this entry to
              {' '}<code>catalog/applications.yaml</code> in the GitOps repository through a pull request:</p>
            <pre><code>{data.suggestion}</code></pre>
          </div>
        )}
        {data.problems.map((p, i) => <p key={i} className={`badge ${p.severity === 'error' ? 'red' : 'amber'}`}>{p.message}</p>)}
      </div>

      <div className="card">
        <div className="card-head"><h3>Depends on</h3></div>
        {data.dependsOn.length === 0 ? <p className="muted">Nothing recorded.</p> : (
          <ul className="catalog-refs">
            {data.dependsOn.map(r => <li key={r.relation + r.ref}><span className="muted">{r.relation}</span> <Ref r={r} /> <span className="muted">({r.kind})</span></li>)}
          </ul>
        )}
      </div>

      <div className="card">
        <div className="card-head"><h3>If this project fails</h3></div>
        {data.affected.length === 0 ? <p className="muted">Nothing else in the catalog depends on it.</p> : (
          <>
            <p className="muted">{Object.entries(byKind).map(([k, n]) => `${n} ${k}${n === 1 ? '' : 's'}`).join(', ')} affected.</p>
            <ul className="catalog-refs">
              {data.affected.map(a => <li key={a.ref}><Ref r={a} /> <span className="muted">{a.path.length > 2 ? `via ${a.path.slice(1, -1).map(refName).join(' → ')}` : 'directly'}</span></li>)}
            </ul>
          </>
        )}
      </div>
    </>
  )
}
