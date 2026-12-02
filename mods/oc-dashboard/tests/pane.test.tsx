import { expect, test } from 'claude-code/testing'

const PANE = {
  plugin: 'oc-dashboard',
  component: 'Pane',
  requestId: 'oc',
  props: {
    title: 'Workers',
    isFocused: false,
    bodyColumns: 55,
    placement: 'dock',
    scroll: { offset: 0, bodyRows: 40 },
    view: {},
  },
} as const

const STATUS = JSON.stringify({
  providers: [
    { id: 'kilo', state: 'ok' },
    { id: 'zen', state: 'ok' },
    { id: 'codex', state: 'ok', usedPct: 1 },
    { id: 'agy', state: 'missing' },
  ],
  units: [
    { name: 'U-EX4.1', provider: 'kilo', running: true, actIdleS: 3, doing: 'editing', file: 'sub_1.cpp' },
    { name: 'U-EX5.2', provider: 'codex', running: true, actIdleS: 900, doing: 'running the gate', file: 'sub_2.cpp' },
  ],
})

const OPEN = {
  command: 'oc',
  args: '',
  origin: { kind: 'composer' },
  presentation: { isFullscreen: true, columns: 120 },
} as const

test('each thread is one line with its action or stalled time and its file, and nothing can be pressed', async ($, on) => {
  on('command.register', () => ({ value: { command: 'oc' } }))
  on('ui.open', () => ({ value: { isPlaced: true } }))
  on('http.fetch', () => ({ value: { status: 200, ok: true, headers: {}, text: STATUS } }))

  await $.command.run(OPEN)

  for (const surface of ['terminal', 'desktop', 'vscode', 'mobile'] as const) {
    const ui = await $.ui.mount({ ...PANE, surface })
    for (const text of [/ChatGPT/, /X4\.1/, /editing/, /sub_2\.cpp/, /stalled 15m/, /not installed/]) {
      expect(await ui.find({ type: 'Text', text })).toBeDefined()
    }
    expect(await ui.find({ type: 'Button' })).toBeUndefined()
    await ui.unmount()
  }
})

test('Antigravity shows the used share of its weekly quota', async ($, on) => {
  const usage = JSON.stringify({
    command: { name: 'usage', data: { groups: [{ buckets: [{ id: 'gemini-weekly', remaining_fraction: 0.72 }] }] } },
  })
  const status = JSON.stringify({ providers: [{ id: 'agy', state: 'ok' }], units: [] })
  on('command.register', () => ({ value: { command: 'oc' } }))
  on('ui.open', () => ({ value: { isPlaced: true } }))
  on('http.fetch', () => ({ value: { status: 200, ok: true, headers: {}, text: status } }))
  on('env.get', () => ({ value: 'C:\\local' }))
  on('process.run', () => ({
    value: { exitCode: 0, stdout: usage, stderr: '', isStdoutTruncated: false, isStderrTruncated: false },
  }))

  await $.command.run(OPEN)
  const ui = await $.ui.mount({ ...PANE, surface: 'desktop' })

  expect(await ui.find({ type: 'Text', text: /28% used/ })).toBeDefined()
  await ui.unmount()
})

test('an unreachable daemon says so', async ($, on) => {
  on('command.register', () => ({ value: { command: 'oc' } }))
  on('ui.open', () => ({ value: { isPlaced: true } }))
  on('http.fetch', () => ({ value: { status: 500, ok: false, headers: {}, text: '' } }))

  await $.command.run(OPEN)
  const ui = await $.ui.mount({ ...PANE, surface: 'desktop' })

  expect(await ui.find({ type: 'Text', text: /Not connected/ })).toBeDefined()
  await ui.unmount()
})
