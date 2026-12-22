import react from '@vitejs/plugin-react'
import { createHash } from 'node:crypto'
import { readFileSync, readdirSync, writeFileSync } from 'node:fs'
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

// Only emitted app files and these public icons are installable. A missing asset that
// the server answers with the SPA fallback must fail the install, even with HTTP 200.
// The manifest and the apple-touch-icon are left out: a server with CHIRO_APP_NAME answers them
// with its own, which would fail the check. A browser reads them only to install or update the app.
function offlineBuild(): Plugin {
  return {
    name: 'chiro-offline-build',
    apply: 'build',
    writeBundle({ dir }, bundle) {
      if (!dir) throw new Error('Missing output directory')
      const names = Object.keys(bundle).filter((file) => file.startsWith('assets/') || file.startsWith('pdfjs/'))
      names.push('index.html', 'favicon-32.png', 'favicon.svg',
        'icon-192.png', 'icon-512.png', 'icon-maskable-512.png')
      let size = 0
      const assets = names.sort().map((file) => {
        const bytes = readFileSync(`${dir}/${file}`)
        size += bytes.byteLength
        return ['/' + file, 'sha256-' + createHash('sha256').update(bytes).digest('base64')]
      })
      const version = createHash('sha256').update(JSON.stringify(assets)).digest('hex')
      const worker = readFileSync(new URL('./public/sw.js', import.meta.url), 'utf8')
      writeFileSync(`${dir}/sw.js`, worker.replace('/* build */ null', JSON.stringify({ version, size, assets })))
    },
  }
}

// https://vite.dev/config/
export default defineConfig({
  plugins: [react(), pdfjsData(), offlineBuild()],
  server: {
    proxy: {
      '/health': proxy,
      '/version': proxy,
      '/api': proxy,
      '/approvals': proxy,
    },
  },
})
