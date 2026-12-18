import { describe, expect, it } from 'vitest'
import { LOCAL_DEFAULTS, mergeConfig } from './config'

describe('mergeConfig', () => {
  it('uses the values nginx generated for this environment', () => {
    const config = mergeConfig({ oidcAuthority: 'https://auth.dev.example/realms/mercado', grafanaUrl: 'https://grafana.dev.example' })
    expect(config).toEqual({ ...LOCAL_DEFAULTS, oidcAuthority: 'https://auth.dev.example/realms/mercado', grafanaUrl: 'https://grafana.dev.example' })
  })

  it('falls back to the local values for missing, empty or wrong-typed fields', () => {
    expect(mergeConfig(null)).toEqual(LOCAL_DEFAULTS)
    expect(mergeConfig({ oidcAuthority: '', oidcClientId: 42 })).toEqual(LOCAL_DEFAULTS)
  })
})
