import { useEffect, useId, useRef, useState } from 'react'
import { Link, useLocation } from 'react-router-dom'
import { api, fmtTime, logout } from '../api.js'
import { useTheme } from '../theme.js'
import { sarvaikamLink } from '../sarvaikam.js'
import Icon from './Icon.jsx'
import { ago } from './ui.jsx'

export default function AccountControls({ me }) {
  const [open, setOpen] = useState(null)
  const [theme, setTheme] = useTheme()
  const root = useRef(null)
  const panel = useRef(null)
  const opener = useRef(null)
  const id = useId()
  const location = useLocation()
  const community = me.accessTier === 'community'
  useEffect(() => { setOpen(null) }, [location.pathname])
  // Back from GitHub (/?github=connected|error): open the profile panel once so the result is visible
  const [githubNotice] = useState(() => new URLSearchParams(window.location.search).get('github'))
  useEffect(() => {
    if (!githubNotice) return
    setOpen('profile')
    const url = new URL(window.location.href)
    const reason = url.searchParams.get('reason')
    url.searchParams.delete('github'); url.searchParams.delete('reason')
    window.history.replaceState(null, '', url.pathname + url.search + url.hash)
    sessionStorage.setItem('aio.github.notice', githubNotice === 'connected' ? 'connected' : `error:${reason || 'failed'}`)
  }, [githubNotice])
  useEffect(() => {
    if (!open) return
    panel.current?.focus()
    const outside = event => { if (!root.current?.contains(event.target)) setOpen(null) }
    const escape = event => {
      if (event.key === 'Escape') { setOpen(null); opener.current?.focus() }
    }
    document.addEventListener('pointerdown', outside)
    document.addEventListener('keydown', escape)
    return () => {
      document.removeEventListener('pointerdown', outside)
      document.removeEventListener('keydown', escape)
    }
  }, [open])
  const toggle = (name, event) => {
    opener.current = event.currentTarget
    setOpen(value => value === name ? null : name)
  }
  return (
    <div ref={root} className="account-controls" onBlur={event => {
      if (event.relatedTarget && !event.currentTarget.contains(event.relatedTarget)) setOpen(null)
    }}>
      {!community && <button type="button" className="icon-btn account-button" aria-label="Notifications and audit activity"
        aria-expanded={open === 'activity'} aria-controls={`${id}-activity`} onClick={event => toggle('activity', event)}>
        <Icon name="bell" size={20} />
      </button>}
      <button type="button" className="icon-btn account-button profile-button" aria-label="Profile and settings"
        aria-expanded={open === 'profile'} aria-controls={`${id}-profile`} onClick={event => toggle('profile', event)}>
        {me.avatarUrl ? <img src={me.avatarUrl} alt="" /> : <Icon name="user" size={21} />}
      </button>
      {open && <section ref={panel} tabIndex={-1} id={`${id}-${open}`} className="account-panel"
        role="dialog" aria-label={open === 'profile' ? 'Profile and settings' : 'Notifications and audit activity'}>
        <div className="account-panel-head"><h2>{open === 'profile' ? 'Profile & settings' : 'Activity'}</h2>
          <button type="button" className="icon-btn" aria-label="Close panel" onClick={() => { setOpen(null); opener.current?.focus() }}><Icon name="x" /></button>
        </div>
        {open === 'profile' ? <>
          <div className="profile-summary">
            <strong>{me.name || me.login}</strong><span>@{me.login}</span>
            <span className="profile-tier">{me.accessTier || 'Member'}{me.approver ? ' · Production approver' : ''}</span>
          </div>
          <label className="profile-appearance">Appearance
            <select aria-label="Appearance" value={theme} onChange={event => setTheme(event.target.value)}>
              <option value="default">Default</option><option value="bright">Bright</option><option value="dark">Dark</option>
              <option value="auto">Auto (match device)</option>
            </select>
          </label>
          {!community && <GitHubConnection />}
          <a className="account-sarvaikam" href={sarvaikamLink()} target="_blank" rel="noopener">
            <span><strong>Open Sarvaikam</strong><small>AI assistant and app builder, same sign-in</small></span><Icon name="external" size={16} />
          </a>
          <button type="button" className="btn account-logout" onClick={logout}><Icon name="logout" />Log out</button>
        </> : <AuditActivity />}
      </section>}
    </div>
  )
}

function AuditActivity() {
  const [events, setEvents] = useState(null)
  const [error, setError] = useState('')
  const [retry, setRetry] = useState(0)
  useEffect(() => {
    let active = true
    setError('')
    const load = () => api('/api/audit').then(data => {
      if (active) { setEvents(data.slice(0, 8)); setError('') }
    }).catch(failure => { if (active) setError(failure.message) })
    load()
    const timer = setInterval(load, 15000)
    return () => { active = false; clearInterval(timer) }
  }, [retry])
  return <>
    <p className="activity-note">Recent audit activity</p>
    {error && <div role="alert" className="activity-error"><p>{error}</p><button className="btn small" onClick={() => setRetry(value => value + 1)}>Retry</button></div>}
    {!events && !error && <p role="status" className="activity-note">Loading activity…</p>}
    {events?.length === 0 && <p className="activity-note">No activity yet.</p>}
    {!!events?.length && <ul className="activity-list">{events.map(event => <li key={event.id}>
      <div><strong>{event.action.replaceAll('.', ' ')}</strong><time dateTime={event.createdAt} title={fmtTime(event.createdAt)}>{ago(event.createdAt)}</time></div>
      <p>{event.actor}{event.target ? ` · ${event.target}` : ''}</p>
      {event.details && <p className="activity-details">{event.details}</p>}
    </li>)}</ul>}
    <Link className="activity-all" to="/audit">View all audit logs<Icon name="arrow" size={15} /></Link>
  </>
}

const GITHUB_REASONS = {
  state_mismatch: 'The sign-in link was not started from this session. Try again.',
  state_expired: 'The GitHub sign-in took longer than 10 minutes. Try again.',
  no_pending_authorization: 'No GitHub sign-in was in progress. Try again.',
  github_account_connected_to_another_user: 'That GitHub account is already connected to another AIO user.',
  access_denied: 'GitHub authorization was cancelled.',
  missing_code: 'GitHub did not return an authorization code.',
}

/** The signed-in user's own GitHub App connection (tokens never reach the browser). */
function GitHubConnection() {
  const [state, setState] = useState(null)
  const [installs, setInstalls] = useState(null)
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState(() => {
    const n = sessionStorage.getItem('aio.github.notice')
    sessionStorage.removeItem('aio.github.notice')
    if (!n) return null
    return n === 'connected' ? { ok: true, text: 'GitHub connected.' }
      : { ok: false, text: GITHUB_REASONS[n.slice(6)] || 'GitHub connection failed. Try again.' }
  })
  const load = () => api('/api/github/connection').then(s => {
    setState(s)
    if (s.status === 'CONNECTED') api('/api/github/installations').then(setInstalls).catch(() => setInstalls([]))
  }).catch(() => setState({ configured: false }))
  useEffect(() => { load() }, [])
  if (!state) return null
  async function connect() {
    setBusy(true)
    try { const { url } = await api('/api/github/connection/start', { method: 'POST' }); window.location.assign(url) }
    catch (e) { setNotice({ ok: false, text: e.message || 'Could not start GitHub sign-in.' }); setBusy(false) }
  }
  async function disconnect() {
    if (!window.confirm('Disconnect GitHub? AIO stops using your GitHub access. Projects, builds and deployments stay as they are.')) return
    setBusy(true)
    try { setState(await api('/api/github/connection', { method: 'DELETE' })); setInstalls(null); setNotice({ ok: true, text: 'GitHub disconnected.' }) }
    catch (e) { setNotice({ ok: false, text: e.message || 'Could not disconnect.' }) }
    finally { setBusy(false) }
  }
  return (
    <div className="profile-github">
      <h3><Icon name="github" size={15} /> GitHub</h3>
      {notice && <p className={notice.ok ? 'profile-github-ok' : 'error'} role="status">{notice.text}</p>}
      {!state.configured ? <p className="muted">GitHub connections are not set up on this AIO.</p>
        : state.status === 'CONNECTED' ? <>
          <p>Connected as <strong>@{state.login}</strong></p>
          {installs && (installs.length === 0
            ? <p className="muted">The AIO app is not installed on any of your accounts yet.</p>
            : <ul className="profile-github-installs">{installs.map(i =>
                <li key={i.id}>{i.accountLogin} <span className="muted">· {i.repositorySelection === 'all' ? 'all repositories' : 'selected repositories'}{i.suspended ? ' · suspended' : ''}</span></li>)}</ul>)}
          <div className="profile-github-actions">
            {state.installUrl && <a className="btn small" href={state.installUrl} target="_blank" rel="noreferrer">Install on an account</a>}
            <button type="button" className="btn small ghost" disabled={busy} onClick={disconnect}>Disconnect</button>
          </div>
        </> : <>
          <p className="muted">{state.status === 'REVOKED' ? 'Access was revoked or expired on GitHub. Connect again to use your repositories.'
            : 'Connect your GitHub account to use your own repositories. Optional: AIO works without it.'}</p>
          <button type="button" className="btn small" disabled={busy} onClick={connect}><Icon name="github" size={14} />Connect GitHub</button>
        </>}
    </div>
  )
}
