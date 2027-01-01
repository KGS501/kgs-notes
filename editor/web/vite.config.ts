import { defineConfig, type Plugin } from 'vite'
import { mkdirSync, readdirSync, renameSync, rmSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath, URL } from 'node:url'

const outDir = fileURLToPath(new URL('../src/main/assets/kgs-editor', import.meta.url))
const sourcemapsDir = fileURLToPath(new URL('./dist/sourcemaps', import.meta.url))

function relocateSourcemaps(): Plugin {
  return {
    name: 'relocate-sourcemaps',
    closeBundle() {
      rmSync(sourcemapsDir, { recursive: true, force: true })
      mkdirSync(sourcemapsDir, { recursive: true })
      const moveMaps = (dir: string) => {
        for (const entry of readdirSync(dir, { withFileTypes: true })) {
          const full = join(dir, entry.name)
          if (entry.isDirectory()) moveMaps(full)
          else if (entry.name.endsWith('.map')) renameSync(full, join(sourcemapsDir, entry.name))
        }
      }
      moveMaps(outDir)
      const remaining: string[] = []
      const verifyClean = (dir: string) => {
        for (const entry of readdirSync(dir, { withFileTypes: true })) {
          const full = join(dir, entry.name)
          if (entry.isDirectory()) verifyClean(full)
          else if (entry.name.endsWith('.map')) remaining.push(full)
        }
      }
      verifyClean(outDir)
      if (remaining.length > 0) {
        throw new Error(`Unexpected sourcemap files left in Android assets: ${remaining.join(', ')}`)
      }
    },
  }
}

export default defineConfig({
  base: './',
  plugins: [relocateSourcemaps()],
  build: {
    outDir,
    emptyOutDir: true,
    sourcemap: 'hidden',
  },
})
