import { editorLabel } from './editor-labels'
import { isSafeRelativeImageSource } from './markdown-serialization'
import { Node } from '@tiptap/core'
import { Lexer, Marked, Tokenizer, type marked, type Token, type Tokens } from 'marked'

/** Unsupported syntax stays canonical source, independent of edits around it. */
const VOID_TAGS = new Set(['area', 'base', 'br', 'col', 'embed', 'hr', 'img', 'input', 'link', 'meta', 'param', 'source', 'track', 'wbr'])
const PREVIEW_TAGS = new Set(['a', 'b', 'blockquote', 'br', 'code', 'dd', 'del', 'details', 'div', 'dl', 'dt', 'em', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'hr', 'i', 'kbd', 'li', 'mark', 'ol', 'p', 'pre', 's', 'small', 'span', 'strong', 'sub', 'summary', 'sup', 'table', 'tbody', 'td', 'th', 'thead', 'tr', 'u', 'ul'])
const ACTIVE_TAGS = new Set([
  'script', 'style', 'iframe', 'object', 'embed', 'svg', 'math', 'form', 'input', 'textarea',
  'link', 'meta', 'base', 'img', 'video', 'audio',
  'noscript', 'noembed', 'noframes', 'title', 'head', 'template', 'button', 'select', 'option',
  'canvas', 'picture', 'source', 'track', 'applet', 'frame', 'frameset', 'portal',
])
const MAX_PREVIEW_DEPTH = 32
const MAX_PREVIEW_NODES = 2000

interface InlineTagFrame {
  length: number
  noClose: Set<string>
  unclosed: Map<string, Set<number>>
  paired: Map<string, Map<number, number>>
}

class PreservingLexer extends Lexer {
  inlineTagFrames: InlineTagFrame[] = []

  override inlineTokens(src: string, tokens?: Token[]): Token[] {
    this.inlineTagFrames.push({
      length: src.length,
      noClose: new Set(),
      unclosed: new Map(),
      paired: new Map(),
    })
    try {
      return super.inlineTokens(src, tokens)
    } finally {
      this.inlineTagFrames.pop()
    }
  }
}

function pairedHtmlLength(source: string, opening: string, frame?: InlineTagFrame): number {
  const tag = /^<([a-z][a-z0-9-]*)(?=[\s/>])/i.exec(opening)?.[1]?.toLowerCase()
  if (!tag || VOID_TAGS.has(tag) || /\/>$/.test(opening)) return opening.length
  const frameOffset = frame && source.length <= frame.length ? frame.length - source.length : -1
  if (frame && frameOffset >= 0) {
    if (frame.noClose.has(tag)) return opening.length
    if (frame.unclosed.get(tag)?.has(frameOffset)) return opening.length
    const cached = frame.paired.get(tag)?.get(frameOffset)
    if (cached !== undefined) return cached
  }
  const closePattern = new RegExp(`</${tag}(?=[\\s>])`, 'i')
  if (!closePattern.test(source.slice(opening.length))) {
    if (frame && frameOffset >= 0) frame.noClose.add(tag)
    return opening.length
  }
  const tags = new RegExp(`<(/?)${tag}(?=[\\s/>])(?:"[^"]*"|'[^']*'|[^'">])*>`, 'gi')
  const openStack: number[] = []
  const matchedPairs: Array<[number, number]> = []
  for (const match of source.matchAll(tags)) {
    const index = match.index!
    if (match[1]) {
      const start = openStack.pop()
      if (start !== undefined) {
        const pairLength = index + match[0].length - start
        if (openStack.length === 0) return index + match[0].length
        matchedPairs.push([start, pairLength])
      }
    } else if (!/\/>$/.test(match[0])) {
      openStack.push(index)
    }
  }
  // Reached EOF without closing the initial tag: memoize every scanned open tag
  // so repeated unclosed tags never trigger quadratic re-scans.
  if (frame && frameOffset >= 0) {
    let unclosed = frame.unclosed.get(tag)
    if (!unclosed) { unclosed = new Set(); frame.unclosed.set(tag, unclosed) }
    for (const start of openStack) unclosed.add(frameOffset + start)
    if (matchedPairs.length > 0) {
      let paired = frame.paired.get(tag)
      if (!paired) { paired = new Map(); frame.paired.set(tag, paired) }
      for (const [start, pairLength] of matchedPairs) paired.set(frameOffset + start, pairLength)
    }
  }
  return opening.length
}

let duplicateDefinitions = 0

/** Links around images have no editable rich form; keep their exact source. */
function linkedImage(token: Tokens.Link): Tokens.Generic | undefined {
  const image = token.tokens?.find((child): child is Tokens.Image => child.type === 'image')
  if (!image) return undefined
  return { type: 'sourceLinkedImage', raw: token.raw, text: token.raw, kind: 'Linked image',
    src: image.href, alt: image.text, href: token.href }
}

/** A private Marked instance avoids accumulating global tokenizer registrations. */
export function preservingMarked(): typeof marked {
  const instance = new Marked({
    tokenizer: {
      blockquote(source) {
        const token = Tokenizer.prototype.blockquote.call(this, source)
        if (!token) return false
        const marker = /^\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION)\][ \t]*(?:\n|$)/.exec(token.text)
        if (!marker) return token
        return { ...token, type: 'markdownAlert', alertType: marker[1], tokens: this.lexer.blockTokens(token.text.slice(marker[0].length)) }
      },
      html(source) {
        const token = Tokenizer.prototype.html.call(this, source)
        return token ? { ...token, type: 'sourceHtmlBlock' } : false
      },
      def(source) {
        const token = Tokenizer.prototype.def.call(this, source)
        // Marked drops later duplicate labels from the token stream. Keep their
        // source under a label no reference can match (Rich Mode rejects NUL).
        if (token && this.lexer.tokens.links[token.tag]) {
          duplicateDefinitions += 1
          return { ...token, tag: `\u0000duplicate-${duplicateDefinitions}` }
        }
        return token
      },
      link(source) {
        const token = Tokenizer.prototype.link.call(this, source)
        return token && token.type === 'link' ? linkedImage(token) ?? token : token
      },
      reflink(source, links) {
        const token = Tokenizer.prototype.reflink.call(this, source, links)
        return token && token.type === 'link' ? linkedImage(token) ?? token : token
      },
      tag(source) {
        const before = { ...this.lexer.state }
        const token = Tokenizer.prototype.tag.call(this, source)
        if (!token) return false // Let CommonMark autolinks and literal text tokenize normally.
        const frames = (this.lexer as PreservingLexer).inlineTagFrames
        const length = pairedHtmlLength(source, token.raw, frames?.at(-1))
        if (length > token.raw.length) Object.assign(this.lexer.state, before)
        return { ...token, raw: source.slice(0, length), text: source.slice(0, length), type: 'sourceHtmlInline' }
      },
    },
  })
  // MarkdownManager uses Marked's documented Lexer with the instance's defaults.
  return Object.assign(instance, { Lexer: PreservingLexer }) as unknown as typeof marked
}

/** Parse inert template contents; only newly created allowlisted elements enter the live DOM. */
function htmlPreview(source: string): DocumentFragment {
  const template = document.createElement('template')
  template.innerHTML = source
  const preview = document.createDocumentFragment()
  let nodes = 0
  let exceeded = false
  function copy(node: globalThis.Node, parent: globalThis.Node, depth: number) {
    if (exceeded) return
    if (depth > MAX_PREVIEW_DEPTH || ++nodes > MAX_PREVIEW_NODES) {
      exceeded = true
      return
    }
    if (node.nodeType === 3) { parent.appendChild(document.createTextNode(node.textContent ?? '')); return }
    if (node.nodeType !== 1) return
    const element = node as HTMLElement
    const tag = element.localName.toLowerCase()
    if (ACTIVE_TAGS.has(tag)) return
    const destination = PREVIEW_TAGS.has(tag) ? document.createElement(tag) : parent
    if (destination !== parent) {
      // Never copy events, style, arbitrary attributes or resource-loading elements.
      if (tag === 'details' && element.hasAttribute('open')) (destination as HTMLElement).setAttribute('open', '')
      if (tag === 'a') {
        const href = element.getAttribute('href') ?? ''
        if (!/[\u0000-\u0020\u007f-\u009f]/.test(href) && /^(https?:\/\/|mailto:|tel:|#)/i.test(href)) {
          (destination as HTMLElement).setAttribute('href', href)
          ;(destination as HTMLElement).setAttribute('rel', 'noopener noreferrer')
        }
      }
      for (const attr of tag === 'ol' ? ['start'] : tag === 'td' || tag === 'th' ? ['colspan', 'rowspan'] : []) {
        const value = element.getAttribute(attr)
        const max = attr === 'start' ? 99 : 20
        if (value && /^\d{1,2}$/.test(value) && Number(value) > 0 && Number(value) <= max) {
          (destination as HTMLElement).setAttribute(attr, value)
        }
      }
      parent.appendChild(destination)
    }
    for (let child = element.firstChild; child && !exceeded; child = child.nextSibling) {
      copy(child, destination, depth + 1)
    }
  }
  for (let child = template.content.firstChild; child && !exceeded; child = child.nextSibling) {
    copy(child, preview, 1)
  }
  return exceeded ? document.createDocumentFragment() : preview
}

const KINDS = new Set(['HTML', 'Metadata', 'Footnote', 'Math', 'Directive', 'Footnote reference', 'Link reference', 'Linked image'])
function requireString(value: unknown) { if (typeof value !== 'string') throw new RangeError('Expected source text') }
function requireKind(value: unknown) { if (typeof value !== 'string' || !KINDS.has(value)) throw new RangeError('Unknown source kind') }

function capsule(name: string, inline: boolean, tokenName: string) {
  return Node.create({
    name, group: inline ? 'inline' : 'block', inline, atom: true, selectable: true, marks: '',
    addAttributes: () => ({ source: { default: '', validate: requireString }, kind: { default: 'HTML', validate: requireKind } }),
    parseHTML: () => [],
    renderHTML: ({ node }) => [inline ? 'span' : 'div', { 'data-source-capsule': name }, node.attrs.source],
    markdownTokenName: tokenName,
    parseMarkdown: token => ({ type: name, attrs: { source: token.raw ?? '', kind: token.kind ?? 'HTML' } }),
    renderMarkdown: node => node.attrs.source,
    addNodeView() {
      return ({ node }) => {
        const dom = document.createElement(inline ? 'span' : 'div')
        const source = String(node.attrs.source)
        const kind = String(node.attrs.kind)
        dom.contentEditable = 'false'
        dom.dataset.sourceCapsule = name
        dom.className = `source-capsule ${inline ? 'source-capsule--inline' : 'source-capsule--block'}`
        dom.setAttribute('role', 'group')
        dom.dataset.sourceKind = kind
        dom.dataset.sourceComment = String(/^\s*<!--/.test(source))
        dom.setAttribute('aria-label', `${editorLabel(kind)}. ${editorLabel('sourceHint')}`)
        dom.title = editorLabel('sourceTitle')
        if (kind === 'HTML' && !/^\s*<!--/.test(source)) {
          dom.append(htmlPreview(source))
          if (dom.childNodes.length > 0) { dom.classList.add('source-capsule--preview'); return { dom } }
        }
        const label = document.createElement('span')
        label.className = 'source-capsule-label'
        label.textContent = /^\s*<!--/.test(source) ? editorLabel('Comment') : editorLabel(kind)
        dom.append(label)
        if (!/^\s*<!--/.test(source)) {
          const code = document.createElement('code')
          code.textContent = source
          dom.append(code)
        }
        return { dom }
      }
    },
  })
}

export const SourceHtmlBlock = capsule('sourceHtmlBlock', false, 'sourceHtmlBlock')
export const SourceHtmlInline = capsule('sourceHtmlInline', true, 'sourceHtmlInline')

function directive(source: string): string | undefined {
  const opening = /^ {0,3}(:{3,})[^\n]*\n/.exec(source)
  if (!opening) return undefined
  let depth = 1
  let offset = opening[0].length
  let codeFence: { marker: string; length: number } | undefined
  while (offset < source.length) {
    const nextBreak = source.indexOf('\n', offset)
    const lineEnd = nextBreak === -1 ? source.length : nextBreak
    const line = source.slice(offset, lineEnd)
    offset = nextBreak === -1 ? source.length : nextBreak + 1
    const fence = /^ {0,3}(`{3,}|~{3,})(.*)/.exec(line)
    if (codeFence) {
      if (fence && fence[1][0] === codeFence.marker && fence[1].length >= codeFence.length && !fence[2].trim()) codeFence = undefined
      continue
    }
    if (fence) { codeFence = { marker: fence[1][0], length: fence[1].length }; continue }
    const marker = /^ {0,3}(:{3,})(.*)/.exec(line)
    if (!marker) continue
    if (marker[2].trim()) depth += 1
    else if (marker[1].length >= opening[1].length) depth -= 1
    if (depth === 0) return source.slice(0, lineEnd)
  }
  return source // An unfinished directive must also survive without losing its contents.
}

function matchDisplayMath(source: string): string | undefined {
  const opening = /^ {0,3}\$\$/.exec(source)
  if (!opening) return undefined
  const afterOpen = opening[0].length
  if (source.indexOf('$$', afterOpen) < 0) return undefined
  const firstBreak = source.indexOf('\n', afterOpen)
  const firstLineRest = firstBreak === -1 ? source.slice(afterOpen) : source.slice(afterOpen, firstBreak)
  if (/[^\s]/.test(firstLineRest)) {
    const single = /^[^\n]+\$\$[ \t]*$/.exec(firstLineRest)
    return single ? source.slice(0, afterOpen + single[0].length) : undefined
  }
  if (firstBreak === -1 || source.indexOf('$$', firstBreak + 1) < 0) return undefined
  let offset = firstBreak + 1
  while (offset <= source.length) {
    const nextBreak = source.indexOf('\n', offset)
    const lineEnd = nextBreak === -1 ? source.length : nextBreak
    const line = source.slice(offset, lineEnd)
    if (/^ {0,3}\$\$[ \t]*$/.test(line)) return source.slice(0, lineEnd)
    if (nextBreak === -1) break
    offset = nextBreak + 1
  }
  return undefined
}

export const SourceBlock = capsule('sourceBlock', false, 'sourceBlock').extend({
  markdownTokenizer: {
    name: 'sourceBlock', level: 'block',
    // Marked passes the remaining source without its first character, so only a
    // position after a newline is a real line start; `\---` stays a paragraph.
    // Paragraphs end at a blank line anyway, so scanning past `\n\n` is wasted work.
    start: source => {
      const blank = source.indexOf('\n\n')
      const scope = blank >= 0 ? source.slice(0, blank) : source
      const match = /\n {0,3}(?:\[\^[^\]\n]+\]:|\$\$(?:[ \t]*$|[^\n]+\$\$[ \t]*$)|:{3,}|---[ \t]*$|\+\+\+[ \t]*$)/m.exec(scope)
      return match ? match.index + 1 : -1
    },
    tokenize(source, tokens) {
      if (tokens.length === 0) {
        const metaOpen = /^(---|\+\+\+)[ \t]*\n/.exec(source)
        if (metaOpen && source.indexOf(`\n${metaOpen[1]}`, metaOpen[0].length - 1) >= 0) {
          const metadata = /^(---|\+\+\+)[ \t]*\n[\s\S]*?\n\1[ \t]*(?=\n|$)/.exec(source)
          if (metadata && /^[\w-]+\s*[:=]/m.test(metadata[0])) return { type: 'sourceBlock', raw: metadata[0], kind: 'Metadata' }
        }
      }
      const footnote = /^ {0,3}\[\^[^\]\n]+\]:[^\n]*(?:\n(?:[ \t]*\n)*(?: {4}|\t)[^\n]*)*/.exec(source)
      if (footnote) return { type: 'sourceBlock', raw: footnote[0], kind: 'Footnote' }
      const math = matchDisplayMath(source)
      if (math) return { type: 'sourceBlock', raw: math, kind: 'Math' }
      const container = directive(source)
      if (container) return { type: 'sourceBlock', raw: container, kind: 'Directive' }
      return undefined
    },
  },
})

export const SourceFootnoteReference = capsule('sourceFootnoteReference', true, 'sourceFootnoteReference').extend({
  markdownTokenizer: {
    name: 'sourceFootnoteReference', level: 'inline', start: source => source.indexOf('[^'),
    tokenize(source) {
      const reference = /^\[\^[^\]\n]+\]/.exec(source)
      return reference ? { type: 'sourceFootnoteReference', raw: reference[0], kind: 'Footnote reference' } : undefined
    },
  },
})

/** Link reference definitions stay visible, deletable and byte-exact. */
export const SourceDefinition = capsule('sourceDefinition', false, 'def').extend({
  parseMarkdown: token => ({ type: 'sourceDefinition', attrs: { source: (token.raw ?? '').replace(/\n+$/, ''), kind: 'Link reference' } }),
})

/** A linked image previews its picture; the outer destination stays in its source. */
export const SourceLinkedImage = capsule('sourceLinkedImage', true, 'sourceLinkedImage').extend({
  addAttributes: () => ({ source: { default: '', validate: requireString }, kind: { default: 'Linked image', validate: requireKind },
    src: { default: '', validate: requireString }, alt: { default: '', validate: requireString } }),
  parseMarkdown: token => ({ type: 'sourceLinkedImage', attrs: {
    source: token.raw ?? '', kind: 'Linked image', src: String(token.src ?? ''), alt: String(token.alt ?? ''),
  } }),
  addNodeView() {
    return ({ node }) => {
      const dom = document.createElement('span')
      dom.contentEditable = 'false'
      dom.dataset.sourceCapsule = 'sourceLinkedImage'
      dom.dataset.sourceKind = 'Linked image'
      dom.dataset.sourceComment = 'false'
      dom.className = 'source-capsule source-capsule--inline source-capsule--linked-image'
      dom.setAttribute('role', 'group')
      dom.setAttribute('aria-label', `${editorLabel('Linked image')}. ${editorLabel('sourceHint')}`)
      dom.title = editorLabel('sourceTitle')
      const src = String(node.attrs.src)
      // Only a safe relative image resource is requested; the outer link is never navigable here.
      if (isSafeRelativeImageSource(src)) {
        const image = document.createElement('img')
        image.src = src
        image.alt = String(node.attrs.alt)
        image.className = 'inline-image inline-image--linked'
        image.draggable = false
        dom.classList.add('source-capsule--preview')
        dom.append(image)
      } else {
        const label = document.createElement('span')
        label.className = 'source-capsule-label'
        label.textContent = editorLabel('Linked image')
        const code = document.createElement('code')
        code.textContent = String(node.attrs.source)
        dom.append(label, code)
      }
      return { dom }
    }
  },
})
