import { api } from '../api.js'
import Icon from '../components/Icon.jsx'
import { Avatar, Empty, PageHead, SkeletonTable, ago } from '../components/ui.jsx'
import { Stale, useAction, usePoll } from '../hooks.jsx'

const TIER = { admin: 'blue', business: 'green', community: 'gray' }

/** Admin: AIO users, their tier at last sign-in, and suspension (stops sign-in, sessions and queued work). */
export default function Users({ me }) {
  const { data, error, stale, refresh } = usePoll(() => api('/api/users'), 30000)
  const { busy, run } = useAction(refresh)
  const users = (data || []).slice().sort((a, b) => (b.lastLoginAt || '').localeCompare(a.lastLoginAt || ''))

  function suspend(u) {
    if (!confirm(`Suspend ${u.login}? They are signed out, cannot sign in, and work queued for them stops.`)) return
    run(`u-${u.id}`, () => api(`/api/users/${u.id}/suspend`, { method: 'POST' }), `${u.login} suspended`)
  }
  const reinstate = u => run(`u-${u.id}`, () => api(`/api/users/${u.id}/reinstate`, { method: 'POST' }), `${u.login} reinstated`)

  return (
    <>
      <Stale stale={stale} error={error} onRetry={refresh} />
      <PageHead title="Users" sub="Access tier comes from the identity provider at each sign-in. Suspending works inside AIO only." />
      {!data ? <SkeletonTable rows={4} cols={5} /> : users.length === 0
        ? <div className="card"><Empty icon="user" title="Nobody has signed in yet" /></div>
        : (
          <div className="card flush">
            <table className="stack-table">
              <thead><tr><th>User</th><th>Tier</th><th>Last sign-in</th><th>Status</th><th /></tr></thead>
              <tbody>
                {users.map(u => {
                  const self = u.login === me?.login
                  return (
                    <tr key={u.id}>
                      <td className="stack-title"><span style={{ display: 'inline-flex', gap: 10, alignItems: 'center' }}>
                        <Avatar name={u.name || u.login} size={28} /><span><b>{u.login}</b>{u.name && <div className="muted fl-small">{u.name}</div>}</span></span></td>
                      <td data-label="Tier">{u.accessTier ? <span className={`badge ${TIER[u.accessTier] || 'gray'}`}>{u.accessTier}</span> : <span className="muted">not recorded</span>}</td>
                      <td data-label="Last sign-in" className="nowrap" title={u.lastLoginAt ? new Date(u.lastLoginAt).toLocaleString() : ''}>{u.lastLoginAt ? ago(u.lastLoginAt) : '—'}</td>
                      <td data-label="Status">{u.suspendedAt
                        ? <><span className="badge red">Suspended</span><div className="muted fl-small">by {u.suspendedBy} · {ago(u.suspendedAt)}</div></>
                        : <span className="badge green">Active</span>}</td>
                      <td style={{ textAlign: 'right', whiteSpace: 'nowrap' }}>
                        {u.suspendedAt
                          ? <button className={`btn small${busy === `u-${u.id}` ? ' busy' : ''}`} disabled={!!busy} onClick={() => reinstate(u)}><Icon name="undo" size={12} />Reinstate</button>
                          : !self && <button className={`btn small danger${busy === `u-${u.id}` ? ' busy' : ''}`} disabled={!!busy} onClick={() => suspend(u)}><Icon name="lock" size={12} />Suspend</button>}
                      </td>
                    </tr>
                  )
                })}
              </tbody>
            </table>
          </div>
        )}
    </>
  )
}
