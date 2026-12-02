import { useEffect, useRef, useState } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { ArrowRight, LoaderCircle } from 'lucide-react'
import { aborted, client, problem, resetApiSession, sessionExpiredEvent } from './data/api'
import { ApiError } from './data/protocol'
import type { User } from './data/types'
import { Workspace } from './Workspace'
import { Brand, Feedback } from './WorkspaceParts'
import { clearWorkspaceNavigation } from './navigation'
import { clearNoteDrafts, retainNoteDraftsForAccount } from './noteDrafts'

type Screen =
  | { name: 'checking' }
  | { name: 'unreachable'; message: string }
  | { name: 'login'; message?: string }
  | { name: 'user'; user: User }

function accountCache() {
  return new QueryClient({
    defaultOptions: { queries: { retry: false, staleTime: 0, gcTime: 0 } },
  })
}

export function App({ adminUrl }: { adminUrl?: string } = {}) {
  const [screen, setScreen] = useState<Screen>({ name: 'checking' })
  const [initialCache] = useState(accountCache)
  const cache = useRef(initialCache)
  const current = useRef<Screen>(screen)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [dark, setDark] = useState(() => localStorage.getItem('zhixu-workspace-theme') === 'dark')
  const busyRef = useRef(false)

  function show(next: Screen) {
    if (next.name === 'user') {
      if (next.user.mustChangePassword) clearNoteDrafts()
      else retainNoteDraftsForAccount(next.user.id)
    }
    current.current = next
    setScreen(next)
    setError('')
  }

  function clear(message?: string) {
    resetApiSession()
    clearNoteDrafts()
    cache.current.clear()
    cache.current = accountCache()
    if (current.current.name === 'user') clearWorkspaceNavigation()
    show({ name: 'login', message })
  }

  async function identify(signal?: AbortSignal) {
    show({ name: 'checking' })
    try {
      const user = await client.me(signal)
      if (!user?.enabled) clear('账号当前不可用。')
      else show({ name: 'user', user })
    } catch (failure) {
      if (aborted(failure)) return
      if (failure instanceof ApiError && failure.status === 401) return
      show({ name: 'unreachable', message: problem(failure) })
    }
  }

  useEffect(() => {
    const controller = new AbortController()
    function expired() {
      clear(current.current.name === 'user' ? '会话已失效，请重新登录。' : undefined)
    }
    window.addEventListener(sessionExpiredEvent, expired)
    void identify(controller.signal)
    return () => {
      controller.abort()
      window.removeEventListener(sessionExpiredEvent, expired)
    }
  }, [])

  async function action(operation: () => Promise<void>) {
    if (busyRef.current) return
    busyRef.current = true
    setBusy(true)
    setError('')
    try {
      await operation()
    } catch (failure) {
      if (!aborted(failure)) {
        setError(failure instanceof ApiError && failure.status === 401 && current.current.name === 'login'
          ? failure.message + '（HTTP 401）' : problem(failure))
      }
    } finally {
      busyRef.current = false
      setBusy(false)
    }
  }

  const logout = () => action(async () => {
    await client.logout()
    clear('已退出登录。')
  })

  return <div className="zhixu-workspace" data-theme={dark ? 'dark' : 'light'}>
    {screen.name === 'user' && !screen.user.mustChangePassword
      ? <QueryClientProvider client={cache.current}>
        <Workspace key={screen.user.id} user={screen.user} logout={logout} logoutBusy={busy} logoutError={error}
          adminUrl={adminUrl} dark={dark} toggleTheme={() => {
            localStorage.setItem('zhixu-workspace-theme', dark ? 'light' : 'dark')
            setDark(!dark)
          }} />
      </QueryClientProvider>
      : <div className="auth-view">
        <section className="auth-card" aria-labelledby="auth-title">
          <Brand />
          {screen.name === 'checking' && <>
            <h1 id="auth-title">正在连接工作台</h1>
            <p className="waiting" role="status"><LoaderCircle size={18} className="spinner" />正在检查登录会话…</p>
          </>}
          {screen.name === 'unreachable' && <>
            <h1 id="auth-title">工作台连接失败</h1>
            <Feedback error={screen.message} retry={() => void identify()} />
          </>}
          {screen.name === 'login' && <Login busy={busy} error={error} message={screen.message}
            submit={(username, password) => action(async () => {
              const user = await client.login(username, password)
              if (!user?.enabled) throw new Error('账号当前不可用。')
              show({ name: 'user', user })
            })} />}
          {screen.name === 'user' && <PasswordForm busy={busy} error={error} logout={logout}
            submit={(currentPassword, newPassword) => action(async () => {
              await client.changePassword(currentPassword, newPassword)
              clear('密码已修改，请使用新密码登录。')
            })} />}
        </section>
      </div>}
  </div>
}

function Login({ busy, error, message, submit }: {
  busy: boolean; error: string; message?: string
  submit: (username: string, password: string) => Promise<void>
}) {
  return <>
    <h1 id="auth-title">登录工作台</h1>
    {message && <p className="auth-message" role="status">{message}</p>}
    <form className="auth-form" onSubmit={event => {
      event.preventDefault()
      const fields = new FormData(event.currentTarget)
      void submit(String(fields.get('username') ?? '').trim(), String(fields.get('password') ?? ''))
    }}>
      <label>账号<input name="username" autoComplete="username" required /></label>
      <label>密码<input name="password" type="password" autoComplete="current-password" required /></label>
      {error && <Feedback error={error} />}
      <button type="submit" className="primary-button" disabled={busy}>{busy ? '正在登录…' : '登录'}<ArrowRight size={17} /></button>
    </form>
  </>
}

function PasswordForm({ busy, error, logout, submit }: {
  busy: boolean; error: string; logout: () => Promise<void>
  submit: (currentPassword: string, newPassword: string) => Promise<void>
}) {
  const [validation, setValidation] = useState('')
  return <>
    <h1 id="auth-title">修改初始密码</h1>
    <p className="auth-message">修改后，请使用新密码重新登录。</p>
    <form className="auth-form" onSubmit={event => {
      event.preventDefault()
      const fields = new FormData(event.currentTarget)
      const next = String(fields.get('next') ?? '')
      if (next !== fields.get('confirm')) {
        setValidation('两次输入的新密码不一致。')
        return
      }
      setValidation('')
      void submit(String(fields.get('current') ?? ''), next)
    }}>
      <label>当前密码<input name="current" type="password" autoComplete="current-password" required /></label>
      <label>新密码<input name="next" type="password" autoComplete="new-password" required /></label>
      <label>确认新密码<input name="confirm" type="password" autoComplete="new-password" required /></label>
      {(validation || error) && <Feedback error={validation || error} />}
      <button type="submit" className="primary-button" disabled={busy}>{busy ? '正在提交…' : '修改密码'}</button>
      <button type="button" className="back-link" disabled={busy} onClick={() => void logout()}>退出登录</button>
    </form>
  </>
}

