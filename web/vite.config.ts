import react from '@vitejs/plugin-react'
import { readFileSync, readdirSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { defineConfig, type Plugin } from 'vite'

// The Ktor server runs on :8080 during development (`./gradlew :server:run`); CHIRO_SERVER points elsewhere.
const server = process.env.CHIRO_SERVER ?? 'http://localhost:8080'
// The Host header stays the dev server's: chiro refuses a change whose Origin is not the host it reached.
const proxy = { target: server, changeOrigin: false }

/**
 * What pdf.js fetches by name while it draws a PDF this browser decrypted: the standard fonts, the
 * character maps, and its image decoders written in JavaScript (the app's content security policy
 * allows no WebAssembly). Served under /pdfjs/, from the package as it is.
 */
function pdfjsData(): Plugin {
  const root = fileURLToPath(new URL('./node_modules/pdfjs-dist/', import.meta.url))
  const folders: Record<string, (name: string) => boolean> = {
    standard_fonts: () => true,
    cmaps: () => true,
    // The two decoders as JavaScript, and the licences of exactly those.
    wasm: (name) => name.endsWith('_nowasm_fallback.js') || /^LICENSE_(PDFJS_)?(JBIG2|OPENJPEG)$/.test(name),
  }
  const files = () =>
    Object.entries(folders).flatMap(([folder, wanted]) =>
      readdirSync(`${root}${folder}`)
        .filter(wanted)
        .map((name) => `${folder}/${name}`),
    )
  return {
    name: 'chiro-pdfjs-data',
    generateBundle() {
      for (const file of files()) this.emitFile({ type: 'asset', fileName: `pdfjs/${file}`, source: readFileSync(`${root}${file}`) })
    },
    configureServer(dev) {
      const known = new Set(files())
      dev.middlewares.use('/pdfjs', (request, response, next) => {
        const file = decodeURIComponent((request.url ?? '').split('?')[0]).replace(/^\//, '')
        if (!known.has(file)) return next()
        if (file.endsWith('.js')) response.setHeader('Content-Type', 'text/javascript')
        response.end(readFileSync(`${root}${file}`))
      })
    },
  }
}

// https://vite.dev/config/
export default defineConfig({
  plugins: [react(), pdfjsData()],
  server: {
    proxy: {
      '/health': proxy,
      '/version': proxy,
      '/api': proxy,
      '/approvals': proxy,
    },
  },
})
