import { test } from 'node:test'
import assert from 'node:assert/strict'
import { editAndReopen, renderer, settle } from './renderer.mjs'

const lastFormatting = view => view.messages.filter(({ type }) => type === 'formatting').at(-1)?.commands ?? []

for (const { command, element, saved } of [
  { command: 'underline', element: 'u', saved: '<u>Pack</u> the map' },
  { command: 'strikethrough', element: 's', saved: '~~Pack~~ the map' },
]) {
  test(`the ${command} command formats the selection, reports itself and toggles off`, async () => {
    const view = renderer()
    try {
      view.bridge.load('Pack the map')
      view.editor.commands.setTextSelection({ from: 1, to: 5 })
      view.bridge.run(command)
      await settle()
      assert.equal(view.root.querySelector(element)?.textContent, 'Pack')
      assert.equal(view.bridge.markdown(), saved)
      assert.ok(lastFormatting(view).includes(command))
      view.bridge.run(command)
      await settle()
      assert.equal(view.bridge.markdown(), 'Pack the map')
      assert.ok(!lastFormatting(view).includes(command))
    } finally { view.close() }
  })
}

test('underline and strikethrough stay editable next to other formatting after saving and reopening', () => {
  const source = 'A <u>quiet</u> and ~~loud~~ day\n\n- [ ] <u>**both**</u>\n\n| Head |\n| --- |\n| <u>cell</u> |\n'
  const { saved, edited, reopened } = editAndReopen(source, editor => {
    editor.commands.setTextSelection(1)
    editor.commands.insertContent('Such ')
  })
  assert.ok(saved.startsWith('Such A <u>quiet</u> and ~~loud~~ day'), saved)
  assert.ok(saved.includes('- [ ] <u>**both**</u>'), saved)
  assert.equal(reopened, edited)
})

test('underline tags with attributes and tags inside code keep their exact source', () => {
  const view = renderer()
  try {
    const source = '<u class="x">kept</u> and `<u>literal</u>`'
    view.bridge.load(source)
    assert.equal(view.root.querySelectorAll('[data-source-capsule]').length, 1)
    assert.equal(view.root.querySelector('code')?.textContent, '<u>literal</u>')
    assert.equal(view.bridge.markdown(), source)
  } finally { view.close() }
})
