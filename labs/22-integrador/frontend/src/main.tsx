import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import App from './App'
import { CALLBACK_PATH, createUserManager } from './auth'
import { loadConfig } from './config'
import './styles.css'

async function start() {
  const config = await loadConfig()
  const userManager = createUserManager(config)

  // Vuelta de Keycloak (/callback?code=...&state=...): canjeamos el código por los tokens ANTES de
  // montar React. Si se hiciera en un useEffect, StrictMode lo ejecutaría dos veces y el segundo
  // canje fallaría (el código es de un solo uso).
  if (window.location.pathname === CALLBACK_PATH) {
    try {
      await userManager.signinRedirectCallback()
    } catch (error) {
      console.error('No se pudo completar el login', error)
    }
    window.history.replaceState({}, '', '/') // que el código no quede en la barra ni en el historial
  }

  createRoot(document.getElementById('root')!).render(
    <StrictMode>
      <App config={config} userManager={userManager} />
    </StrictMode>,
  )
}

start()
