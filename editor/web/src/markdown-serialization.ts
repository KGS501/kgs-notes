import type { Node as TiptapNode } from '@tiptap/core'
import CodeBlock from '@tiptap/extension-code-block'
import Heading from '@tiptap/extension-heading'
import Link from '@tiptap/extension-link'
import Paragraph from '@tiptap/extension-paragraph'
import { TableCell, TableHeader } from '@tiptap/extension-table'
import TaskItem from '@tiptap/extension-task-item'
import StarterKit from '@tiptap/starter-kit'

/**
 * Context-aware Markdown output for edited blocks. Unedited blocks keep their
 * original source (see source-preservation.ts); these renderers make sure an
 * edited block reparses to the same structure and text.
 */

export const IMAGE_EXTENSIONS = /\.(avif|gif|jpe?g|png|svg|webp)(?:[?#].*)?$/i

/** Only relative image paths without control chars or URI schemes may load into <img>. */
export function isSafeRelativeImageSource(src: string): boolean {
  if (!src || /[\u0000-\u001f\u007f]/.test(src)) return false
  const trimmed = src.trim()
  if (!trimmed || trimmed.startsWith('\\') || /^[/\\]{2}/.test(trimmed) || /^[a-z][a-z0-9+.-]*:/i.test(trimmed)) return false
  return IMAGE_EXTENSIONS.test(trimmed)
}

/** Characters that begin a block construct when they start a paragraph line. */
export function escapeLineStarts(markdown: string): string {
  return markdown.split('\n').map(line => {
    const indent = /^[ \t]*/.exec(line)![0]
    // Four columns of indentation would turn the line into indented code.
    if (/^(?: {4}|\t| {0,3}\t)/.test(line)) return `&#32;${line.slice(1)}`
    const rest = line.slice(indent.length)
    let escaped = rest
      .replace(/^(#{1,6})(?=[ \t]|$)/, '\\$1')
      .replace(/^([-+*])(?=[ \t]|$)/, '\\$1')
      .replace(/^(\d{1,9})([.)])(?=[ \t]|$)/, '$1\\$2')
      .replace(/^([=-])(?=[=-]*[ \t]*$)/, '\\$1')
    // A pipe row followed by a delimiter row would become a table.
    if (escaped === rest && /\|/.test(rest) && /^\|?[ \t]*:?-+:?[ \t]*(?:\|[ \t]*:?-+:?[ \t]*)*\|?[ \t]*$/.test(rest)) {
      escaped = rest.replace(/(^|[^\\])\|/g, '$1\\|')
    }
    return indent + escaped
  }).join('\n')
}

/** Trailing `#` runs would be read as an optional closing sequence. */
export function escapeHeadingText(markdown: string): string {
  return markdown.replace(/(^|[ \t])(#+)([ \t]*)$/, '$1\\$2$3')
}

function balancedParentheses(value: string): boolean {
  let depth = 0
  for (let index = 0; index < value.length; index += 1) {
    const character = value[index]
    if (character === '\\') { index += 1; continue }
    if (character === '(') depth += 1
    if (character === ')' && --depth < 0) return false
  }
  return depth === 0
}

/** A link or image destination that reparses to exactly `url`. */
export function markdownDestination(url: string): string {
  if (url === '') return '<>'
  if (/[\s<>\u0000-\u001f\u007f]/.test(url) || !balancedParentheses(url.replace(/\\/g, ''))) {
    return `<${url.replace(/[\\<>]/g, '\\$&').replace(/\r/g, '%0D').replace(/\n/g, '%0A')}>`
  }
  return url.replace(/\\/g, '\\\\')
}

export function markdownTitle(title: string): string {
  return title ? ` "${title.replace(/[\\"]/g, '\\$&')}"` : ''
}

/** Brackets in image descriptions must not end or open the label early. */
export function markdownLabel(text: string): string {
  return text.replace(/(\\*)([[\]])/g, (_match, slashes: string, bracket: string) =>
    slashes.length % 2 === 0 ? `${slashes}\\${bracket}` : `${slashes}${bracket}`)
}

function longestRun(text: string, marker: string): number {
  let longest = 0
  for (const match of text.matchAll(marker === '`' ? /`+/g : /~+/g)) longest = Math.max(longest, match[0].length)
  return longest
}

/** Fenced code whose delimiter cannot be closed by any line of its own content. */
export function fencedCode(text: string, language: string): string {
  const marker = language.includes('`') ? '~' : '`'
  const fence = marker.repeat(Math.max(3, longestRun(text, marker) + 1))
  return `${fence}${language}\n${text}\n${fence}`
}

export const SafeParagraph = Paragraph.extend({
  renderMarkdown(node, helpers, context) {
    const rendered = this.parent?.(node, helpers, context) ?? ''
    return node.content?.length ? escapeLineStarts(rendered) : rendered
  },
})

/** Attribute validators also reject forged values arriving through clipboard slice context. */
export function validateString(value: unknown) {
  if (value != null && typeof value !== 'string') throw new RangeError('Expected text attribute')
}

export const SafeHeading = Heading.extend({
  addAttributes() {
    const parent = this.parent?.() ?? {}
    return { ...parent, level: { ...parent.level, validate: (value: unknown) => {
      if (!Number.isInteger(value) || (value as number) < 1 || (value as number) > 6) throw new RangeError('Invalid heading level')
    } } }
  },
  renderMarkdown(node, helpers) {
    const level = node.attrs?.level ? parseInt(String(node.attrs.level), 10) : 1
    if (!node.content) return ''
    return `${'#'.repeat(level)} ${escapeHeadingText(helpers.renderChildren(node.content).replace(/\n/g, ' '))}`
  },
})

export const SafeCodeBlock = CodeBlock.extend({
  addAttributes() {
    const parent = this.parent?.() ?? {}
    return { ...parent, language: { ...parent.language, validate: (value: unknown) => {
      validateString(value)
      if (typeof value === 'string' && /[\u0000-\u001f]/.test(value)) throw new RangeError('Invalid code language')
    } } }
  },
  renderMarkdown(node, helpers) {
    const language = String(node.attrs?.language || '')
    return fencedCode(node.content ? helpers.renderChildren(node.content) : '', language)
  },
})

const LINK_REL = 'noopener noreferrer nofollow'

export const SafeLink = Link.extend({
  addOptions() {
    const parent = this.parent?.()
    return {
      ...parent,
      HTMLAttributes: {
        ...(parent?.HTMLAttributes ?? {}),
        target: null,
        rel: LINK_REL,
        class: null,
      },
    }
  },
  addAttributes() {
    const parent = this.parent?.() ?? {}
    return {
      ...parent,
      href: { ...parent.href, validate: validateString },
      title: { ...parent.title, validate: validateString },
      class: {
        default: null,
        parseHTML: () => null,
        renderHTML: () => ({}),
        validate: (value: unknown) => {
          if (value != null) throw new RangeError('Disallowed link class')
        },
      },
      target: {
        default: null,
        parseHTML: () => null,
        renderHTML: () => ({}),
        validate: (value: unknown) => {
          if (value != null) throw new RangeError('Disallowed link target')
        },
      },
      rel: {
        default: LINK_REL,
        parseHTML: () => null,
        renderHTML: () => ({ rel: LINK_REL }),
        validate: (value: unknown) => {
          if (value != null && value !== LINK_REL) throw new RangeError('Disallowed link rel')
        },
      },
    }
  },
  renderMarkdown(node, helpers) {
    const href = String(node.attrs?.href ?? '')
    const title = String(node.attrs?.title ?? '')
    return `[${helpers.renderChildren(node)}](${markdownDestination(href)}${markdownTitle(title)})`
  },
})

const MAX_ORDERED_LIST_START = 999_999_999
const ORDERED_LIST_TYPES = new Set(['1', 'a', 'A', 'i', 'I'])
const OrderedListBase = (StarterKit.config.addExtensions?.call({ options: {} } as never) ?? [])
  .find(extension => extension.name === 'orderedList') as TiptapNode

export const SafeOrderedList = OrderedListBase.extend({
  addAttributes() {
    const parent = this.parent?.() ?? {}
    return {
      ...parent,
      start: {
        ...parent.start,
        default: 1,
        parseHTML: (element: HTMLElement) => {
          if (!element.hasAttribute('start')) return 1
          const value = Number.parseInt(element.getAttribute('start') || '', 10)
          return Number.isInteger(value) && value >= 1 && value <= MAX_ORDERED_LIST_START ? value : 1
        },
        validate: (value: unknown) => {
          if (!Number.isInteger(value) || (value as number) < 1 || (value as number) > MAX_ORDERED_LIST_START) {
            throw new RangeError('Invalid ordered list start')
          }
        },
      },
      type: {
        default: null,
        parseHTML: () => null,
        renderHTML: () => ({}),
        validate: (value: unknown) => {
          if (value != null && (typeof value !== 'string' || !ORDERED_LIST_TYPES.has(value))) {
            throw new RangeError('Invalid ordered list type')
          }
        },
      },
    }
  },
})

export const SafeTaskItem = TaskItem.extend({
  addAttributes() {
    const parent = this.parent?.() ?? {}
    return {
      ...parent,
      checked: {
        ...parent.checked,
        validate: (value: unknown) => {
          if (typeof value !== 'boolean') throw new RangeError('Invalid task item checked value')
        },
      },
    }
  },
})

const MAX_TABLE_SPAN = 20
const TABLE_ALIGNS = new Set(['left', 'center', 'right'])

function parseTableSpan(element: HTMLElement, attr: 'colspan' | 'rowspan'): number {
  const raw = element.getAttribute(attr)
  if (raw == null) return 1
  const value = Number.parseInt(raw, 10)
  if (!Number.isInteger(value) || value < 1) return 1
  return Math.min(value, MAX_TABLE_SPAN)
}

function validateTableSpan(value: unknown) {
  if (!Number.isInteger(value) || (value as number) < 1 || (value as number) > MAX_TABLE_SPAN) {
    throw new RangeError('Invalid table span')
  }
}

function validateTableAlign(value: unknown) {
  if (value != null && (typeof value !== 'string' || !TABLE_ALIGNS.has(value))) {
    throw new RangeError('Invalid table alignment')
  }
}

function safeTableCellAttributes(parent: Record<string, Record<string, unknown>>) {
  return {
    ...parent,
    colspan: {
      ...parent.colspan,
      default: 1,
      parseHTML: (element: HTMLElement) => parseTableSpan(element, 'colspan'),
      validate: validateTableSpan,
    },
    rowspan: {
      ...parent.rowspan,
      default: 1,
      parseHTML: (element: HTMLElement) => parseTableSpan(element, 'rowspan'),
      validate: validateTableSpan,
    },
    colwidth: {
      default: null,
      parseHTML: () => null,
      renderHTML: () => ({}),
      validate: (value: unknown) => {
        if (value != null) throw new RangeError('Disallowed table colwidth')
      },
    },
    align: {
      ...parent.align,
      default: null,
      validate: validateTableAlign,
    },
  }
}

export const SafeTableCell = TableCell.extend({
  addAttributes() {
    return safeTableCellAttributes((this.parent?.() ?? {}) as Record<string, Record<string, unknown>>)
  },
})

export const SafeTableHeader = TableHeader.extend({
  addAttributes() {
    return safeTableCellAttributes((this.parent?.() ?? {}) as Record<string, Record<string, unknown>>)
  },
})

export function imageMarkdown(attrs: Record<string, unknown> | undefined): string {
  const src = String(attrs?.src ?? '')
  const alt = String(attrs?.alt ?? '')
  const title = String(attrs?.title ?? '')
  return `![${markdownLabel(alt)}](${markdownDestination(src)}${markdownTitle(title)})`
}
