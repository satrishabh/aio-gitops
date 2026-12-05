import { Link } from 'react-router-dom'
import { api } from '../api.js'
import Icon from '../components/Icon.jsx'
import { Empty, PageHead, SkeletonTable, ago } from '../components/ui.jsx'
import { Stale, useAction, usePoll } from '../hooks.jsx'

const STATUS = {
  RUNNING: ['blue', 'Running'],
  RETRY_SCHEDULED: ['amber', 'Retry scheduled'],
  MANUAL_INTERVENTION: ['red', 'Stopped'],
  SUCCEEDED: ['green', 'Done'],
  PENDING: ['gray', 'Queued'],
}
const STEP_MARK = { DONE: '✓', SKIPPED: '–', WARNING: '!', FAILED: '✗', PENDING: '…' }
const STEP_TONE = { DONE: 'green', SKIPPED: 'gray', WARNING: 'amber', FAILED: 'red', PENDING: 'gray' }
const label = key => key.toLowerCase().replaceAll('_', ' ')

function Status({ status }) {
  const [tone, text] = STATUS[status] || ['gray', status]
  return <span className={`badge ${tone}`}>{text}</span>
}

function Steps({ steps }) {
  if (!steps?.length) return <span className="muted">—</span>
  return (
    <ul className="op-steps" aria-label="Steps">
      {steps.map(s => (
        <li key={s.step} className={`op-step ${STEP_TONE[s.status] || 'gray'}`} title={s.detail || `${label(s.step)}: ${s.status}`}>
          <span aria-hidden="true">{STEP_MARK[s.status] || '·'}</span> {label(s.step)}
          {s.attempts > 1 && <span className="muted"> ×{s.attempts}</span>}
        </li>
      ))}
    </ul>
  )
}

function When({ op }) {
  if (op.status === 'RETRY_SCHEDULED' && op.nextAttemptAt)
    return <>next try {new Date(op.nextAttemptAt).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}</>
  if (op.status === 'MANUAL_INTERVENTION') return <>after {op.attempts} of {op.maxAttempts} attempts</>
  return <>attempt {op.attempts || 1}</>
}

function Table({ rows, kind, busy, retry }) {
  return (
    <div className="card flush">
      <table className="stack-table op-table">
        <thead><tr><th>Project</th><th>Status</th><th>Steps</th><th>Last error</th><th>Started</th><th /></tr></thead>
        <tbody>
          {rows.map(op => {
            const key = `${kind}-${op.id}`
            const canRetry = op.status !== 'SUCCEEDED' && op.status !== 'RUNNING'
            return (
              <tr key={op.id}>
                <td className="stack-title">
                  {kind === 'onboarding' ? <Link to={`/projects/${op.projectId}`}><b>{op.project}</b></Link> : <b>{op.project}</b>}
                  <div className="muted fl-small">by {kind === 'onboarding' ? op.startedBy : op.deletedBy}</div>
                </td>
                <td data-label="Status"><Status status={op.status} /><div className="muted fl-small"><When op={op} /></div></td>
                <td data-label="Steps"><Steps steps={op.steps} /></td>
                <td data-label="Last error" className={op.lastError ? '' : 'stack-empty'}>{op.lastError ? <code className="op-error">{op.lastError}</code> : ''}</td>
                <td data-label="Started" className="nowrap" title={op.createdAt ? new Date(op.createdAt).toLocaleString() : ''}>{op.createdAt ? ago(op.createdAt) : '—'}</td>
                <td className="op-actions">
                  {canRetry && (
                    <button className={`btn small${busy === key ? ' busy' : ''}`} disabled={!!busy} onClick={() => retry(op)}>
                      <Icon name="refresh" size={12} />Retry now
                    </button>
                  )}
                </td>
              </tr>
            )
          })}
        </tbody>
      </table>
    </div>
  )
}

const DRIFT = {
  undeclared: ['amber', 'Not described'],
  orphaned: ['amber', 'No longer in AIO'],
  'deprecated-deployed': ['amber', 'Deprecated, still deployed'],
  'multi-route': ['red', 'Conflicting route'],
  error: ['red', 'Catalog error'],
}

/** Where catalog/ and what AIO runs disagree. Fixes are pull requests to catalog/, so this only reports. */
function Drift() {
  const { data, error, stale, refresh } = usePoll(() => api('/api/catalog/drift'), 60000)
  const items = data?.items || []
  return (
    <>
      <h2 className="section-title">Catalog drift</h2>
      <Stale stale={stale} error={error} onRetry={refresh} />
      {!data ? <SkeletonTable rows={2} cols={3} /> : items.length === 0
        ? <div className="card"><Empty icon="compass" title="Catalog matches AIO" compact>Every onboarded project is described and every declared app still exists.</Empty></div>
        : (
          <div className="card flush">
            <table className="stack-table op-table">
              <thead><tr><th>Entity</th><th>Drift</th><th>What to do</th></tr></thead>
              <tbody>
                {items.map(d => {
                  const [tone, text] = DRIFT[d.kind] || ['gray', d.kind]
                  return (
                    <tr key={d.kind + d.ref + d.message}>
                      <td className="stack-title"><Link to={`/catalog?ref=${encodeURIComponent(d.ref)}`}><b>{d.ref}</b></Link></td>
                      <td data-label="Drift"><span className={`badge ${tone}`}>{text}</span></td>
                      <td data-label="What to do">{d.message}
                        {d.suggestion && (
                          <details className="drift-suggestion"><summary>Entry for catalog/applications.yaml</summary>
                            <pre><code>{d.suggestion}</code></pre></details>
                        )}
                      </td>
                    </tr>
                  )
                })}
              </tbody>
            </table>
          </div>
        )}
      <p className="muted fl-small">Checked against the catalog built {data?.builtAt ? ago(data.builtAt) : '…'}. Fix by pull request to <code>catalog/</code>.</p>
    </>
  )
}

/** Admin view of background work: project setups that have not finished, and project deletions. */
export default function Operations() {
  const { data, error, stale, refresh } = usePoll(() => api('/api/operations'), 15000)
  const { busy, run } = useAction(refresh)
  const onboarding = data?.onboarding || []
  const deletions = data?.deletions || []
  const openDeletions = deletions.filter(d => d.status !== 'SUCCEEDED')
  const stopped = [...onboarding, ...deletions].filter(o => o.status === 'MANUAL_INTERVENTION').length

  const retrySetup = op => run(`onboarding-${op.id}`,
    () => api(`/api/projects/${op.projectId}/onboarding/retry`, { method: 'POST' }),
    r => (r?.status === 'SUCCEEDED' ? `${op.project}: setup finished` : `${op.project}: retried, ${(STATUS[r?.status] || [, r?.status])[1]}`))
  const retryDeletion = op => run(`deletion-${op.id}`,
    () => api(`/api/deletions/${op.id}/retry`, { method: 'POST' }),
    r => (r?.status === 'SUCCEEDED' ? `${op.project}: cleanup finished` : `${op.project}: retried`))

  return (
    <>
      <Stale stale={stale} error={error} onRetry={refresh} />
      <PageHead title="Operations"
        sub={data ? (stopped ? `${stopped} stopped operation${stopped === 1 ? '' : 's'} need${stopped === 1 ? 's' : ''} attention.`
          : 'Background project setup and deletion. Failed steps retry automatically.') : 'Loading…'} />

      <h2 className="section-title">Project setup</h2>
      {!data ? <SkeletonTable rows={2} cols={5} /> : onboarding.length === 0
        ? <div className="card"><Empty icon="check" title="Every project is set up" compact>Unfinished setups appear here until they succeed.</Empty></div>
        : <Table rows={onboarding} kind="onboarding" busy={busy} retry={retrySetup} />}

      <h2 className="section-title">Project deletions</h2>
      {!data ? <SkeletonTable rows={2} cols={5} /> : deletions.length === 0
        ? <div className="card"><Empty icon="trash" title="No deletions yet" compact>Deleted projects and their cleanup steps appear here.</Empty></div>
        : <>
          {openDeletions.length === 0 && <p className="muted fl-small">All cleanups finished. Recent deletions:</p>}
          <Table rows={deletions} kind="deletion" busy={busy} retry={retryDeletion} />
        </>}

      <Drift />
    </>
  )
}
