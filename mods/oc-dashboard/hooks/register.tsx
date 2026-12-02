import { atom, read, update } from 'claude-code'
import type { EngineInterface, Register } from 'claude-code'

import type { Provider, Snapshot, Thread } from '../types'

const PANE = 'oc'
const DAEMON = 'http://127.0.0.1:4777'
const REFRESH_MS = 3000
const QUOTA_MS = 30_000
const QUIET_SECONDS = 120
const PANE_COLUMNS = 55
const NAME_COLUMNS = 16
const DOING_COLUMNS = 16
const GROUPS = [
  { title: 'OpenCode', ids: ['kilo', 'zen'] },
  { title: 'ChatGPT', ids: ['codex'] },
  { title: 'Antigravity', ids: ['agy'] },
]

// Change the tag when the snapshot's fields change: it declines what an earlier
// version stored, which outlives a reload.
const snapshot = atom({ plugin: 'oc-dashboard', key: 'snapshot' } as const, null, {
  shape: 'snapshot-3',
})

const quota = atom({ plugin: 'oc-dashboard', key: 'quota' } as const, null, {
  shape: 'quota-1',
})

// A counter that moves the glint along a working unit's name.
const glint = atom({ plugin: 'oc-dashboard', key: 'glint' } as const, 0, {
  shape: 'glint-1',
})
const GLINT_MS = 60
// frames in one sweep along a name, then the plain frames before the next sweep
const GLINT_STEPS = 12
// the gap of plain frames between sweeps
const GLINT_GAP = 14

function parse(text: string): Snapshot {
  const raw = JSON.parse(text)
  const threads: Thread[] = (raw.units ?? []).map((u: any) => ({
    name: String(u.name).replace(/^U-E/, ''),
    provider: u.provider ?? 'kilo',
    isRunning: Boolean(u.running),
    quietSeconds: Number(u.stalledS ?? u.actIdleS ?? u.idleS ?? 0),
    doing: u.doing ?? 'working',
    // a tool script it ran (gate.py) is not a file it is working on
    file: String(u.file ?? '').endsWith('.py') ? '' : String(u.file ?? ''),
  }))
  // by name, so a cell keeps its place between refreshes
  threads.sort((a, b) => a.provider.localeCompare(b.provider) || a.name.localeCompare(b.name))

  return { providers: raw.providers ?? [], threads }
}

async function refresh($: EngineInterface) {
  let next: Snapshot
  try {
    const res = await $.http.fetch(`${DAEMON}/status`)
    next = res.ok ? parse(res.text) : offline(`the daemon answered ${res.status}`)
  } catch {
    next = offline('the daemon is not running')
  }
  await update($, snapshot, () => next)
}

/** the share of the tightest bucket that is used, or nothing when the report is not a quota report */
function parseQuota(text: string): number | undefined {
  const report = JSON.parse(text)
  if (report.command?.name !== 'usage') return undefined
  const left: number[] = (report.command.data?.groups ?? [])
    .flatMap((g: any) => g.buckets ?? [])
    .map((b: any) => b.remaining_fraction)
    .filter((f: unknown) => typeof f === 'number')

  return left.length === 0 ? undefined : (1 - Math.min(...left)) * 100
}

// `/usage` is answered by agy itself, with no model request, so reading it costs no quota
async function refreshQuota($: EngineInterface) {
  let usedPct: number | undefined
  try {
    const base = await $.env.get('LOCALAPPDATA')
    // one log file, overwritten each time: by default every call would leave a new one
    const log = ['--log-file', `${base}\\Temp\\agy-usage.log`]
    const argv = [`${base}\\agy\\bin\\agy.exe`, ...log, '-p', '/usage', '--output-format', 'json']
    // shorter than the interval, so a hung call never overlaps the next
    const res = await $.process.run(argv, { timeoutMs: 25_000 })
    usedPct = parseQuota(res.stdout)
  } catch {
    usedPct = undefined
  }
  await update($, quota, () => (usedPct === undefined ? null : { usedPct }))
}

function offline(error: string): Snapshot {
  return { error, providers: [], threads: [] }
}

function clock(ms: number): string {
  const d = new Date(ms)
  const two = (n: number) => String(n).padStart(2, '0')

  return `${d.getMonth() + 1}/${d.getDate()} ${two(d.getHours())}:${two(d.getMinutes())}`
}

function age(seconds: number): string {
  return seconds < 5400 ? `${Math.round(seconds / 60)}m` : `${Math.round(seconds / 3600)}h`
}

/** a working unit's name with one bright letter sliding along it; the rest stays plain */
function glinted(Text: any, name: string, frame: number) {
  const step = frame % (GLINT_STEPS + GLINT_GAP)
  if (step >= GLINT_STEPS) return <Text>{name}</Text>
  // constant speed from the first letter to the last
  const at = Math.round((step / (GLINT_STEPS - 1)) * (name.length - 1))

  return (
    <Text>
      {name.slice(0, at)}
      <Text bold color="warning">
        {name[at]}
      </Text>
      {name.slice(at + 1)}
    </Text>
  )
}

function colorOf(t: Thread): string {
  if (!t.isRunning) return 'inactive'

  return t.quietSeconds > QUIET_SECONDS ? 'warning' : 'success'
}

/** the few words beside a provider's name, for when its threads do not say it all */
function headline(parts: Provider[], count: number): { text: string; color: string } {
  const out = parts.find(p => p.state === 'out')
  if (out) {
    const name = parts.length > 1 ? `${out.id} ` : ''

    return { text: `${name}out${out.retryAt ? ` until ${clock(out.retryAt)}` : ''}`, color: 'error' }
  }
  if (parts.every(p => p.state === 'missing')) return { text: 'not installed', color: 'inactive' }
  if (parts.every(p => p.state === 'off')) return { text: 'off', color: 'inactive' }
  const used = parts.find(p => p.usedPct !== undefined)?.usedPct
  const usage = used === undefined ? '' : ` · ${Math.round(used)}% used`

  return { text: count === 0 ? `idle${usage}` : `${count}${usage}`, color: 'inactive' }
}

export const register: Register = on => {
  on('session.start', async ($, e, next) => {
    await $.command.register({
      name: 'oc',
      description: 'Show what each worker thread is doing',
    })
    void $.ui.open({ id: PANE, title: 'Workers', columns: PANE_COLUMNS })
    void refresh($)
    $.clock.every(REFRESH_MS, () => void refresh($))
    void refreshQuota($)
    $.clock.every(QUOTA_MS, () => void refreshQuota($))
    $.clock.every(GLINT_MS, () => void update($, glint, n => n + 1))

    return next(e)
  })

  on('command.run', { command: 'oc' }, async $ => {
    await $.ui.open({ id: PANE, title: 'Workers', columns: PANE_COLUMNS })
    await refresh($)
    await refreshQuota($)

    return { text: 'Worker status opened.' }
  })

  on('ui.render', { component: 'Pane', requestId: PANE }, async ($, e) => {
    const { Box, Text } = $.ui.resolve(e)
    const view = await read($, snapshot)
    if (!view) return <Text dimColor>Reading the daemon…</Text>
    if (view.error) return <Text color="error">Not connected: {view.error}.</Text>

    const frame = (await read($, glint)) ?? 0
    const agy = await read($, quota)
    // the daemon's own figure wins; it reports none for Antigravity yet
    const providers = view.providers.map(p =>
      p.id === 'agy' && p.usedPct === undefined && agy ? { ...p, usedPct: agy.usedPct } : p,
    )

    const groups = GROUPS.map(group => {
      const parts = providers.filter(p => group.ids.includes(p.id))
      const threads = view.threads.filter(t => group.ids.includes(t.provider))

      return { ...group, threads, head: headline(parts, threads.length) }
    })

    if (e.props.placement === 'widget') {
      return (
        <Box flexDirection="column">
          {groups.map(g => (
            <Text>
              {g.title}{' '}
              {g.threads.map(t => (
                <Text color={colorOf(t)}>●</Text>
              ))}
              {g.threads.length === 0 && <Text color={g.head.color}>{g.head.text}</Text>}
            </Text>
          ))}
        </Box>
      )
    }

    return (
      <Box flexDirection="column" gap={1}>
        {groups.map(g => (
          <Box flexDirection="column">
            <Text>
              <Text bold>{g.title}</Text> <Text color={g.head.color}>{g.head.text}</Text>
            </Text>
            {g.threads.map(t => (
              <Box flexDirection="row" columnGap={1}>
                <Box width={NAME_COLUMNS} flexShrink={0}>
                  <Text wrap="truncate-end">
                    <Text color={colorOf(t)}>● </Text>
                    {t.isRunning && t.quietSeconds <= QUIET_SECONDS ? glinted(Text, t.name, frame) : t.name}
                  </Text>
                </Box>
                <Box width={DOING_COLUMNS} flexShrink={0}>
                  {t.quietSeconds > QUIET_SECONDS ? (
                    <Text color="warning" wrap="truncate-end">
                      stalled {age(t.quietSeconds)}
                    </Text>
                  ) : (
                    <Text wrap="truncate-end">{t.doing}</Text>
                  )}
                </Box>
                <Box flexGrow={1} flexShrink={1}>
                  <Text dimColor wrap="truncate-middle">
                    {t.file || '–'}
                  </Text>
                </Box>
              </Box>
            ))}
          </Box>
        ))}
      </Box>
    )
  })
}
