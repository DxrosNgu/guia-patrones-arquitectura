import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// En desarrollo (`npm run dev`) Vite hace lo mismo que nginx en el contenedor: /api → gateway.
// Keycloak acepta http://localhost:5173 como redirect (ver infra/keycloak/mercado-realm.json).
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    strictPort: true,
    proxy: {
      '/api': { target: 'http://localhost:8080' },
    },
  },
})
