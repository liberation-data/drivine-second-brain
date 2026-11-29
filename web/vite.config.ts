import react from '@vitejs/plugin-react'
import { defineConfig } from 'vite'

// `npm run dev` serves the page with hot reload and sends /api to a running `./gradlew app`.
export default defineConfig({
  plugins: [react()],
  base: './',
  build: { outDir: '../src/app/resources/web', emptyOutDir: true },
  server: { proxy: { '/api': 'http://127.0.0.1:5193' } },
})
