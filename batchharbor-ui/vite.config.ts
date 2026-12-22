import react from '@vitejs/plugin-react'
import { defineConfig } from 'vitest/config'

export default defineConfig({
  // The console may live under any path, so every URL is relative.
  base: './',
  plugins: [react()],
  build: {
    outDir: 'target/classes/io/github/brokensbruhh/batchharbor/ui',
    emptyOutDir: true,
    // Fonts and icons stay files: the Content-Security-Policy forbids data: URLs.
    assetsInlineLimit: 0,
    license: { fileName: 'licenses.md' },
  },
  server: {
    // npm run dev shows the console with the data of a running demo.
    proxy: { '/api': { target: process.env.BATCHHARBOR_URL ?? 'http://localhost:8080', rewrite: (path) => '/batchharbor' + path, auth: 'operator:operator' } },
  },
  test: { environment: 'jsdom', include: ['src/**/*.test.{ts,tsx}'] },
})
