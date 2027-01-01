import type { Editor } from '@tiptap/core'

export type EditorViewport = {
  sourceOffset: number
  top: number
  selectionStart: number
  selectionEnd: number
  scrollY?: number
  width?: number
  height?: number
}

type MapEntry = {
  position: number
  length: number
  start: number
  end: number
  offsets?: number[]
}

const last = <T>(values: T[]) => values[values.length - 1]

function offsetAt(entry: MapEntry, index: number): number {
  const clamped = Math.max(0, Math.min(index, entry.length - 1))
  if (entry.offsets) return entry.offsets[clamped]
  if (entry.length === 2) return clamped === 0 ? entry.start : entry.end
  return entry.start + clamped
}

function indexForOffset(entry: MapEntry, offset: number): number {
  if (entry.offsets) {
    let low = 0
    let high = entry.offsets.length
    while (low < high) {
      const mid = (low + high) >>> 1
      if (entry.offsets[mid] < offset) low = mid + 1
      else high = mid
    }
    return low < entry.offsets.length ? low : entry.length - 1
  }
  if (entry.length === 2) return offset <= entry.start ? 0 : 1
  if (offset <= entry.start) return 0
  if (offset >= entry.end) return entry.length - 1
  return offset - entry.start
}

/** A transient source/ProseMirror map. Markdown remains the only content representation. */
export function viewportBridge(editor: Editor, markdown: () => string) {
  let mappedDoc: unknown
  let mappedSource = ''
  let entries: MapEntry[] = []
  let cancelLayoutAnchor = () => {}
  let restoreToken = 0

  function map() {
    const source = markdown()
    if (mappedDoc === editor.state.doc && mappedSource === source) return
    mappedDoc = editor.state.doc
    mappedSource = source
    entries = []
    let cursor = 0
    let decoded: { text: string; offsets: number[]; ends: number[] } | undefined
    const decodedSource = () => {
      if (decoded) return decoded
      const characters: string[] = [], offsets: number[] = [], ends: number[] = []
      const entity = document.createElement('textarea')
      const entityCache = new Map<string, string>()
      const candidates = /\r\n|\r|\\[!"#$%&'()*+,\-./:;<=>?@[\\\]^_`{|}~]|&(?:#[xX][0-9a-fA-F]+|#\d+|[a-zA-Z][a-zA-Z0-9]+);|[\s\S]/g
      for (const match of source.matchAll(candidates)) {
        const raw = match[0]
        let visible = raw
        if (raw === '\r\n' || raw === '\r') visible = '\n'
        else if (raw.startsWith('\\') && raw.length === 2) visible = raw[1]
        else if (raw.startsWith('&') && raw.endsWith(';')) {
          let cached = entityCache.get(raw)
          if (cached === undefined) {
            entity.innerHTML = raw
            cached = entity.value
            entityCache.set(raw, cached)
          }
          visible = cached
        }
        for (const character of visible.split('')) {
          characters.push(character); offsets.push(match.index!); ends.push(match.index! + raw.length)
        }
      }
      return decoded = { text: characters.join(''), offsets, ends }
    }
    editor.state.doc.descendants((node, position) => {
      const text = node.isText ? node.text! : node.isAtom ? String(node.attrs.source ?? node.attrs.src ?? '') : ''
      if (!text) return
      const start = source.indexOf(text, cursor)
      let entry: MapEntry | undefined
      const encodedBeforeMatch = start >= 0 && /[&\\\r]/.test(source.slice(cursor, start)) && node.isText
      if (start >= 0 && !encodedBeforeMatch) {
        entry = { position, length: node.isText ? text.length + 1 : 2, start, end: start + text.length }
      } else {
        // Decode only once for the entire source, even with thousands of encoded
        // text runs. Keep literal code spellings when they are the earlier match.
        const visible = decodedSource()
        let low = 0, high = visible.offsets.length
        while (low < high) {
          const middle = (low + high) >>> 1
          if (visible.offsets[middle] < cursor) low = middle + 1
          else high = middle
        }
        const found = visible.text.indexOf(text, low)
        if (found >= 0 && (start < 0 || visible.offsets[found] < start)) {
          const end = visible.ends[found + text.length - 1]
          if (node.isText) {
            const offsets = [...visible.offsets.slice(found, found + text.length), end]
            entry = { position, length: offsets.length, start: offsets[0], end, offsets }
          } else {
            entry = { position, length: 2, start: visible.offsets[found], end }
          }
        } else if (start >= 0) {
          entry = { position, length: node.isText ? text.length + 1 : 2, start, end: start + text.length }
        }
      }
      if (!entry) entry = { position, length: 2, start: cursor, end: cursor }
      entries.push(entry)
      cursor = entry.end
    })
  }

  function sourceForPosition(position: number) {
    map()
    if (!entries.length) return 0
    // Upper bound for entry.position <= position; preserve first-match boundary priority.
    let low = 0
    let high = entries.length
    while (low < high) {
      const mid = (low + high) >>> 1
      if (entries[mid].position <= position) low = mid + 1
      else high = mid
    }
    const idx = low - 1
    let entry: MapEntry | undefined
    if (idx - 1 >= 0 && position < entries[idx - 1].position + entries[idx - 1].length) {
      entry = entries[idx - 1]
    } else if (idx >= 0 && position < entries[idx].position + entries[idx].length) {
      entry = entries[idx]
    } else {
      entry = entries[low] ?? last(entries)
    }
    return entry ? offsetAt(entry, position - entry.position) : 0
  }

  function positionForSource(offset: number) {
    map()
    if (!entries.length) return Math.min(1, editor.state.doc.content.size)
    let low = 0
    let high = entries.length
    while (low < high) {
      const mid = (low + high) >>> 1
      if (entries[mid].end < offset) low = mid + 1
      else high = mid
    }
    const entry = entries[low] ?? last(entries)
    return Math.min(editor.state.doc.content.size, entry.position + indexForOffset(entry, offset))
  }

  function viewport(): EditorViewport {
    const pos = editor.view.posAtCoords({ left: 21, top: 16 })?.pos ?? 1
    const { from, to } = editor.state.selection
    return { sourceOffset: sourceForPosition(pos), top: editor.view.coordsAtPos(pos).top,
      selectionStart: sourceForPosition(from), selectionEnd: sourceForPosition(to),
      scrollY: window.scrollY, width: window.innerWidth, height: window.innerHeight }
  }

  async function restoreViewport(anchor: EditorViewport) {
    const token = ++restoreToken
    cancelLayoutAnchor()
    if (editor.isDestroyed) return
    let position = positionForSource(anchor.sourceOffset)
    let top = anchor.top
    editor.commands.setTextSelection({ from: positionForSource(anchor.selectionStart), to: positionForSource(anchor.selectionEnd) })
    const align = () => {
      if (token !== restoreToken || editor.isDestroyed) return
      window.scrollTo(0, Math.max(0, window.scrollY + editor.view.coordsAtPos(position).top - top))
    }
    // Wait for layout and focus/IME work before revealing the incoming editor.
    await new Promise<void>(resolve => window.requestAnimationFrame(() => window.requestAnimationFrame(() => {
      if (token !== restoreToken || editor.isDestroyed) { resolve(); return }
      if (anchor.scrollY != null && anchor.width === window.innerWidth && anchor.height === window.innerHeight) {
        window.scrollTo(0, anchor.scrollY)
        position = editor.view.posAtCoords({ left: 21, top: 16 })?.pos ?? position
        top = editor.view.coordsAtPos(position).top
      } else align()
      resolve()
    })))
    if (token !== restoreToken || editor.isDestroyed) return
    // Late image/font sizing must not push the restored content away. Stop anchoring
    // immediately when the person interacts, or the document is edited.
    const paper = document.querySelector('.paper')
    const observer = typeof ResizeObserver === 'undefined' || !paper ? undefined : new ResizeObserver(align)
    observer?.observe(paper!)
    const cancel = () => {
      observer?.disconnect()
      for (const name of ['pointerdown', 'wheel', 'keydown']) document.removeEventListener(name, cancel, true)
      editor.off('update', cancel)
    }
    for (const name of ['pointerdown', 'wheel', 'keydown']) document.addEventListener(name, cancel, true)
    editor.on('update', cancel)
    cancelLayoutAnchor = cancel
  }

  editor.on('destroy', () => {
    restoreToken += 1
    cancelLayoutAnchor()
  })
  return { viewport, restoreViewport }
}
