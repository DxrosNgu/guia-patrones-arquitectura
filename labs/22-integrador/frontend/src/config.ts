// Configuración que CAMBIA ENTRE AMBIENTES (local, dev, prod): dónde está Keycloak y Grafana.
//
// No se hornea en el build (import.meta.env): la misma imagen del frontend sirve en los tres
// ambientes ("build once, deploy many"). nginx genera /config.json al arrancar el contenedor a
// partir de sus variables de entorno (ver nginx/default.conf.template).

export interface AppConfig {
  /** El "issuer" del realm: de aquí oidc-client-ts lee /.well-known/openid-configuration. */
  oidcAuthority: string
  oidcClientId: string
  grafanaUrl: string
}

export const LOCAL_DEFAULTS: AppConfig = {
  oidcAuthority: 'http://localhost:8180/realms/mercado',
  oidcClientId: 'web',
  grafanaUrl: 'http://localhost:3001',
}

/** Mezcla lo que llegó de /config.json con los valores locales; ignora lo que no sea texto. */
export function mergeConfig(raw: unknown): AppConfig {
  const source = (raw ?? {}) as Record<string, unknown>
  const pick = (key: keyof AppConfig) =>
    typeof source[key] === 'string' && source[key] !== '' ? (source[key] as string) : LOCAL_DEFAULTS[key]
  return { oidcAuthority: pick('oidcAuthority'), oidcClientId: pick('oidcClientId'), grafanaUrl: pick('grafanaUrl') }
}

export async function loadConfig(): Promise<AppConfig> {
  try {
    const response = await fetch('/config.json', { cache: 'no-store' })
    // Con `npm run dev` no hay nginx: Vite devuelve index.html y se usan los valores locales.
    return mergeConfig(response.ok ? await response.json() : null)
  } catch {
    return LOCAL_DEFAULTS
  }
}
