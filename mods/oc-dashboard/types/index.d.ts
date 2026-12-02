export type Provider = {
  id: string
  state: string
  usedPct?: number
  retryAt?: number
  note?: string
}

export type Thread = {
  name: string
  provider: string
  isRunning: boolean
  quietSeconds: number
  doing: string
  file: string
}

export type Snapshot = {
  error?: string
  providers: Provider[]
  threads: Thread[]
}

/** Antigravity's weekly quota, as `agy -p /usage` reports it */
export type Quota = {
  usedPct: number
}

declare module 'claude-code' {
  interface PluginState {
    'oc-dashboard': {
      snapshot: Shaped<Snapshot | null>
      quota: Shaped<Quota | null>
      glint: Shaped<number>
    }
  }
}
