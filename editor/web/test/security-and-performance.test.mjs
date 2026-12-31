import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { assets, insertText, renderer, settle } from './renderer.mjs'

const pastedSlice = (context, open = 1) =>
  `<p data-pm-slice="${open} ${open} ${JSON.stringify(context).replace(/"/g, '&quot;')}">Pasted <strong>rich</strong> text</p>`

function pasteHtml(html) {
  const view = renderer()
  try {
    view.bridge.load('')
    view.editor.commands.setTextSelection(1)
    view.editor.view.pasteHTML(html, new view.window.Event('paste'))
    return { json: JSON.parse(JSON.stringify(view.editor.getJSON())), markdown: view.bridge.markdown(), html: view.root.innerHTML }
  } finally { view.close() }
}

test('bundled editor HTML enforces strict img-src self CSP', () => {
  const html = readFileSync(new URL('index.html', assets), 'utf8')
  const csp = html.match(/http-equiv="Content-Security-Policy"\s+content="([^"]+)"/)?.[1] ?? ''
  assert.ok(csp.includes("img-src 'self';"), csp)
  assert.equal(csp.includes('data:'), false, csp)
  assert.equal(csp.includes('blob:'), false, csp)
})

test('SafeLink strips class/target, locks rel, and percent-encodes destination line endings', () => {
  const pasted = pasteHtml('<p><a href="https://example.org/docs" target="_blank" rel="opener" class="forged" title="Guide">Read</a></p>')
  const link = pasted.json.content[0].content[0].marks.find(mark => mark.type === 'link')
  assert.equal(link.attrs.href, 'https://example.org/docs')
  assert.equal(link.attrs.title, 'Guide')
  assert.equal(link.attrs.class, null)
  assert.equal(link.attrs.target, null)
  assert.equal(link.attrs.rel, 'noopener noreferrer nofollow')
  assert.equal(pasted.html.includes('target='), false, pasted.html)
  assert.equal(pasted.html.includes('forged'), false, pasted.html)
  assert.ok(pasted.html.includes('rel="noopener noreferrer nofollow"'), pasted.html)

  // Line endings inside destinations must be percent-encoded inside <...>.
  const view = renderer()
  try {
    view.bridge.load('Intro')
    view.editor.commands.setContent({
      type: 'doc',
      content: [{
        type: 'paragraph',
        content: [{
          type: 'text',
          text: 'link',
          marks: [{ type: 'link', attrs: { href: 'https://example.org/a\r\nb' } }],
        }],
      }],
    })
    assert.equal(view.bridge.markdown(), '[link](<https://example.org/a%0D%0Ab>)')
  } finally { view.close() }
})

test('SafeOrderedList, SafeTaskItem, and SafeTableCell/Header sanitize HTML paste and reject forged slice contexts', () => {
  const ordered = pasteHtml('<ol start="999999999999" type="a"><li><p>Item</p></li></ol>')
  assert.equal(ordered.json.content[0].type, 'orderedList')
  assert.equal(ordered.json.content[0].attrs.start, 1)
  assert.equal(ordered.json.content[0].attrs.type, null)

  // Absurd pasted table spans are clamped to 20 (never 9999) and colwidth is stripped.
  const table = pasteHtml(
    '<table><tr><th colspan="9999" rowspan="9999" colwidth="500" style="text-align:center"><p>Head</p></th></tr>' +
    '<tr><td colspan="9999" rowspan="50" colwidth="400"><p>Body</p></td></tr></table>',
  )
  const headerCells = table.json.content[0].content[0].content
  const bodyCells = table.json.content[0].content[1].content
  const headerCell = headerCells.at(-1)
  const bodyCell = bodyCells.at(-1)
  assert.ok(headerCells.length <= 25, `Expected clamped table width, got ${headerCells.length}`)
  assert.equal(headerCell.attrs.colspan, 20)
  assert.ok(headerCell.attrs.rowspan >= 1 && headerCell.attrs.rowspan <= 20)
  assert.equal(headerCell.attrs.colwidth, null)
  assert.equal(headerCell.attrs.align, 'center')
  assert.equal(bodyCell.attrs.colspan, 20)
  assert.ok(bodyCell.attrs.rowspan >= 1 && bodyCell.attrs.rowspan <= 20)
  assert.equal(bodyCell.attrs.colwidth, null)

  // Forged ProseMirror slice contexts with invalid attributes must be rejected.
  const forged = [
    ['orderedList', { start: 0 }],
    ['orderedList', { start: 1_000_000_000 }],
    ['orderedList', { start: '1 onclick=alert(1)' }],
    ['orderedList', { type: '" onclick=alert(1)' }],
    ['taskItem', { checked: 'true' }],
    ['taskItem', { checked: 1 }],
    ['tableCell', { colspan: 9999 }],
    ['tableCell', { rowspan: 0 }],
    ['tableCell', { colwidth: [999] }],
    ['tableCell', { align: 'left; background:url(https://evil.invalid)' }],
    ['tableHeader', { colspan: 9999 }],
    ['tableHeader', { colwidth: [123] }],
  ]
  for (const context of forged) {
    const result = pasteHtml(pastedSlice(context))
    assert.deepEqual(
      result.json.content.filter(node => node.content).map(node => node.type),
      ['paragraph'],
      JSON.stringify(context),
    )
    assert.equal(result.markdown, 'Pasted **rich** text', JSON.stringify(context))
  }
})

test('image scheme allowlist blocks non-relative and data URIs in attachmentImage, SourceLinkedImage, and HTML paste', () => {
  const unsafeSources = [
    'https://tracker.invalid/pixel.png',
    'http://tracker.invalid/pixel.png',
    '//tracker.invalid/pixel.png',
    '/\\\\tracker.invalid/pixel.png',
    '\\\\\\\\tracker.invalid/pixel.png',
    'DATA:image/png;base64,iVBORw0KGgoAAAANSUhEUg.png',
    'data:image/svg+xml,<svg/>.svg',
    'blob:https://example.org/123.png',
    'file:///etc/passwd#.png',
    'javascript:alert(1)#.png',
  ]
  const view = renderer()
  try {
    for (const src of unsafeSources) {
      view.bridge.load(`![alt](<${src}>)`)
      assert.equal(view.root.querySelectorAll('img[src]').length, 0, `Inline image must block ${src}`)
      assert.equal(view.root.querySelectorAll('.attachment-card').length, 1, `Should render inert card for ${src}`)

      view.bridge.load(`[![alt](<${src}>)](https://example.org)`)
      assert.equal(view.root.querySelectorAll('img[src]').length, 0, `Linked image must block ${src}`)
      assert.ok(view.root.querySelector('[data-source-capsule="sourceLinkedImage"] code'), `Linked image falls back to code for ${src}`)
    }

    // Safe relative images render normally.
    view.bridge.load('![ok](../../.kgs-notes-attachments/note/0123abcd-0123-4567-89ab-0123456789ab.png)')
    assert.equal(view.root.querySelectorAll('img.inline-image').length, 1)
  } finally { view.close() }

  // HTML paste rejects DATA:/remote images and strips width/height on allowed relative images.
  const pastedData = pasteHtml('<p><img src="DATA:image/png;base64,AAAA" width="999" height="999">After</p>')
  assert.equal(pastedData.html.includes('<img'), false)
  const pastedRemote = pasteHtml('<p><img src="https://tracker.invalid/a.png">After</p>')
  assert.equal(pastedRemote.html.includes('<img'), false)
  const pastedRelative = pasteHtml('<p><img src="images/pic.png" alt="ok" width="999" height="999"></p>')
  const imageNode = pastedRelative.json.content.find(node => node.type === 'image')
  assert.ok(imageNode, JSON.stringify(pastedRelative.json))
  assert.equal(imageNode.attrs.src, 'images/pic.png')
  assert.equal(imageNode.attrs.width, null)
  assert.equal(imageNode.attrs.height, null)
})

test('htmlPreview caps depth and node count, strips expanded active tags, and blocks C1 control chars in href', () => {
  const view = renderer()
  try {
    // Exceeds MAX_PREVIEW_DEPTH = 32 -> falls back to code view cleanly while preserving source.
    const deep = '<div>'.repeat(40) + 'deep' + '</div>'.repeat(40)
    view.bridge.load(deep)
    const deepCapsule = view.root.querySelector('[data-source-capsule="sourceHtmlBlock"]')
    assert.equal(deepCapsule.classList.contains('source-capsule--preview'), false)
    assert.ok(deepCapsule.querySelector('code')?.textContent.includes('deep'))
    assert.equal(view.bridge.markdown(), deep)

    // Exceeds MAX_PREVIEW_NODES = 2000 -> falls back to code view cleanly.
    const wide = '<div>' + '<span>x</span>'.repeat(1200) + '</div>'
    view.bridge.load(wide)
    const wideCapsule = view.root.querySelector('[data-source-capsule="sourceHtmlBlock"]')
    assert.equal(wideCapsule.classList.contains('source-capsule--preview'), false)
    assert.equal(view.bridge.markdown(), wide)

    // Expanded ACTIVE_TAGS and C1 control chars in href are stripped.
    const hostile = '<div><noscript>no</noscript><template>tpl</template><button>btn</button><select><option>opt</option></select><canvas>c</canvas><picture><source src="x"></picture><a href="https://example.org/\u0085bad">Bad</a><a href="https://example.org/ok">Ok</a></div>'
    view.bridge.load(hostile)
    assert.equal(view.root.querySelectorAll('noscript, template, button, select, option, canvas, picture, source').length, 0)
    const anchors = view.root.querySelectorAll('a')
    assert.equal(anchors[0].hasAttribute('href'), false)
    assert.equal(anchors[1].getAttribute('href'), 'https://example.org/ok')
    assert.equal(view.bridge.markdown(), hostile)
  } finally { view.close() }
})

test('O(N) tokenizer guards handle thousands of unclosed tags, directives, and math blocks quickly', () => {
  const view = renderer()
  try {
    const parseCases = [
      ['unclosed html tags', '<span>'.repeat(4000)],
      ['unclosed html tags with one close', '<span>'.repeat(4000) + '</span>'],
      ['many closed directives', ':::note\ncontent\n:::\n\n'.repeat(400)],
      ['unclosed multiline math', '$$\n' + 'x + y\n'.repeat(4000)],
      ['many unclosed inline math lines', '$$x\n'.repeat(4000)],
    ]
    for (const [name, source] of parseCases) {
      const start = performance.now()
      view.editor.markdown.parse(source)
      const elapsed = performance.now() - start
      assert.ok(elapsed < 1500, `${name} parse took ${elapsed.toFixed(1)}ms`)
    }
    // Also verify full load + exact source preservation on each pattern.
    for (const [name, source] of [
      ['unclosed html tags', '<span>'.repeat(300) + '</span>'],
      ['closed directives', ':::note\ncontent\n:::\n\n'.repeat(50)],
      ['unclosed multiline math', '$$\n' + 'x + y\n'.repeat(500)],
      ['unclosed inline math lines', '$$x\n'.repeat(500)],
    ]) {
      view.bridge.load(source)
      assert.equal(view.bridge.markdown(), source, name)
    }
  } finally { view.close() }
})

test('change IPC uses leading + trailing throttle with flushChanges, blur flush, and formatting dedup', async () => {
  const view = renderer()
  try {
    view.bridge.load('Hello')
    const initialFormattingCount = view.messages.filter(m => m.type === 'formatting').length

    // Leading edge emits immediately on first edit.
    insertText(view.editor, 6, '1')
    assert.equal(view.changes().length, 1)
    assert.equal(view.changes().at(-1).markdown, 'Hello1')

    // Rapid edits during 150ms cooldown are coalesced without extra IPC.
    insertText(view.editor, 7, '2')
    insertText(view.editor, 8, '3')
    assert.equal(view.changes().length, 1)
    assert.equal(view.bridge.markdown(), 'Hello123')

    // Explicit flushChanges delivers the coalesced markdown immediately.
    view.bridge.flushChanges()
    assert.equal(view.changes().length, 2)
    assert.equal(view.changes().at(-1).markdown, 'Hello123')

    // Wait out any cooldown, then test trailing edge emission.
    await settle(200)
    insertText(view.editor, 9, '4')
    assert.equal(view.changes().length, 3)
    insertText(view.editor, 10, '5')
    assert.equal(view.changes().length, 3)
    await settle(200)
    assert.equal(view.changes().length, 4)
    assert.equal(view.changes().at(-1).markdown, 'Hello12345')

    // Formatting dedup: moving cursor across plain text does not re-emit identical empty formatting.
    view.editor.commands.focus()
    view.editor.commands.setTextSelection(1)
    view.editor.commands.setTextSelection(3)
    view.editor.commands.setTextSelection(5)
    assert.equal(view.messages.filter(m => m.type === 'formatting').length, initialFormattingCount)

    // setThemeColors accepts only allowlisted keys and valid hex colors.
    view.bridge.setThemeColors({
      primary: '#112233',
      surface: 'red; background:url(https://evil.invalid)',
      evil: '#112233',
    })
    assert.equal(view.window.document.documentElement.style.getPropertyValue('--kgs-primary'), '#112233')
    assert.equal(view.window.document.documentElement.style.getPropertyValue('--kgs-surface'), '')
    assert.equal(view.window.document.documentElement.style.getPropertyValue('--kgs-evil'), '')
  } finally { view.close() }
})

test('setReadOnly toggles readonly class, disables editing, and blocks image drag listeners', async () => {
  const view = renderer()
  try {
    view.bridge.load('First\n\n![pic](images/pic.png)\n\nSecond')
    view.bridge.setReadOnly(true)
    assert.equal(view.editor.isEditable, false)
    assert.equal(view.window.document.documentElement.classList.contains('readonly'), true)

    const image = view.root.querySelector('img.inline-image')
    assert.ok(image)
    const down = new view.window.Event('pointerdown', { bubbles: true, cancelable: true })
    Object.assign(down, { isPrimary: true, button: 0, pointerId: 1, clientX: 10, clientY: 10 })
    image.dispatchEvent(down)
    await settle(460)
    assert.equal(image.classList.contains('inline-image--dragging'), false)

    view.bridge.setReadOnly(false)
    assert.equal(view.editor.isEditable, true)
    assert.equal(view.window.document.documentElement.classList.contains('readonly'), false)
  } finally { view.close() }
})

test('viewport binary search maps boundaries accurately and restoreViewport cleans up across destroy', async () => {
  const view = renderer()
  try {
    const paragraph = 'Alpha **beta** &amp; gamma.\n\n'
    const source = paragraph.repeat(250)
    view.bridge.load(source)
    const paragraphs = view.root.querySelectorAll('p')
    const targetStrong = paragraphs[180].querySelector('strong').firstChild
    const pos = view.editor.view.posAtDOM(targetStrong, 2)
    const originalCoords = view.editor.view.coordsAtPos
    const originalHit = view.editor.view.posAtCoords
    view.editor.view.coordsAtPos = () => ({ top: 16, bottom: 36, left: 20, right: 20 })
    view.editor.view.posAtCoords = () => ({ pos, inside: pos })
    try {
      const vp = view.bridge.viewport()
      const expected = 180 * paragraph.length + paragraph.indexOf('beta') + 2
      assert.equal(vp.sourceOffset, expected)
    } finally {
      view.editor.view.coordsAtPos = originalCoords
      view.editor.view.posAtCoords = originalHit
    }

    // Destroying mid-restore must not throw or attach listeners after destroy.
    const pending = view.bridge.restoreViewport({ sourceOffset: 100, top: 16, selectionStart: 100, selectionEnd: 100 })
    view.editor.destroy()
    await pending
  } finally {
    view.window.close()
  }
})
