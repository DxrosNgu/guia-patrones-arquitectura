// Login con Authorization Code + PKCE (el flujo que recomienda OAuth 2.1 para una SPA).
//
//   1. "Entrar" → redirige a Keycloak con un code_challenge = SHA-256(code_verifier).
//   2. La persona escribe su contraseña EN KEYCLOAK, nunca en esta página.
//   3. Keycloak vuelve a /callback?code=... ; el código solo sirve junto con el code_verifier,
//      que nunca salió del navegador. Si alguien roba el código en la URL, no le sirve.
//   4. oidc-client-ts canjea código + verifier por los tokens (POST al token endpoint de Keycloak).
//
// A diferencia de token.sh (lab 07, "direct grant"), aquí la app nunca toca la contraseña.
import { UserManager, WebStorageStateStore } from 'oidc-client-ts'
import type { AppConfig } from './config'

export const CALLBACK_PATH = '/callback'

export function createUserManager(config: AppConfig): UserManager {
  const origin = window.location.origin
  return new UserManager({
    authority: config.oidcAuthority,
    client_id: config.oidcClientId, // cliente PÚBLICO: no tiene secret (en un navegador no se puede guardar)
    redirect_uri: `${origin}${CALLBACK_PATH}`,
    post_logout_redirect_uri: `${origin}/`,
    response_type: 'code', // + PKCE: oidc-client-ts lo añade solo (S256)
    scope: 'openid profile',
    // Los tokens se guardan en sessionStorage: sobreviven a un F5 pero mueren al cerrar la pestaña.
    // ⚠️ Cualquier script que corra en la página puede leerlos: la defensa es no tener XSS
    // (React escapa todo) y la Content-Security-Policy de nginx. La alternativa más segura es un
    // BFF (el servidor guarda los tokens y el navegador solo tiene una cookie httpOnly): ver README.
    userStore: new WebStorageStateStore({ store: window.sessionStorage }),
    // El access token dura 10 min: antes de que venza se renueva con el refresh token, sin redirigir.
    automaticSilentRenew: true,
  })
}
