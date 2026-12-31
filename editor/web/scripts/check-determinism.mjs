// Builds the shipped editor assets twice and fails unless both builds are
// byte-identical (source maps embed paths relative to the real output
// directory, so the real directory is used rather than a temporary one).
import { createHash } from 'node:crypto'
import { existsSync, readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { build } from 'vite'

const output = fileURLToPath(new URL('../../src/main/assets/kgs-editor', import.meta.url))
const sourcemaps = fileURLToPath(new URL('../dist/sourcemaps', import.meta.url))

function digest(directory, prefix = '') {
  const files = {}
  if (!existsSync(directory)) return files
  const walk = path => readdirSync(path, { withFileTypes: true }).forEach(entry => {
    const full = join(path, entry.name)
    if (entry.isDirectory()) walk(full)
    else files[prefix + full.slice(directory.length + 1)] = createHash('sha256').update(readFileSync(full)).digest('hex')
  })
  walk(directory)
  return files
}

function snapshot() {
  const assets = digest(output)
  const strayMaps = Object.keys(assets).filter(name => name.endsWith('.map'))
  if (strayMaps.length) {
    console.error(`Sourcemap files must not be shipped in Android assets: ${strayMaps.join(', ')}`)
    process.exit(1)
  }
  return { ...assets, ...digest(sourcemaps, 'dist/sourcemaps/') }
}

await build({ logLevel: 'warn' })
const first = snapshot()
await build({ logLevel: 'warn' })
const second = snapshot()
const names = [...new Set([...Object.keys(first), ...Object.keys(second)])].sort()
const different = names.filter(name => first[name] !== second[name])
for (const name of names) console.log(`${second[name] ?? 'missing'}  ${name}`)
if (different.length) {
  console.error(`Non-deterministic editor build: ${different.join(', ')}`)
  process.exit(1)
}
console.log('Editor build is deterministic.')
