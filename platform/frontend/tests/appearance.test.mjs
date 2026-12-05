import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import vm from 'node:vm'

const source = (await readFile(new URL('../src/appearance.js', import.meta.url), 'utf8')).replaceAll('export ', '')
function setup(saved, legacy = false, blocked = false) {
  let stored = saved
  const events = {}
  const meta = {}
  const media = { matches: false }
  media[legacy ? 'addListener' : 'addEventListener'] = (...args) => { events.system = args.at(-1) }
  const document = { documentElement: { dataset: {}, style: {} }, querySelectorAll: () => [{ setAttribute: (key, value) => { meta[key] = value } }] }
  const context = vm.createContext({ document, window: { matchMedia: () => media, addEventListener: (key, fn) => { events[key] = fn } }, localStorage: {
    getItem: () => { if (blocked) throw Error('blocked'); return stored },
    setItem: (_, value) => { if (blocked) throw Error('blocked'); stored = value },
    removeItem: () => { if (blocked) throw Error('blocked'); stored = null },
  } })
  vm.runInContext(source + '\nglobalThis.api = { getAppearance, setAppearance, subscribeAppearance }', context)
  return { ...context.api, document, media, events, meta, save: value => { stored = value } }
}
test('manual modes apply immediately, notify subscribers, and survive system changes', () => {
  const app = setup('invalid')
  assert.equal(app.getAppearance(), 'default')
  let updates = 0
  const unsubscribe = app.subscribeAppearance(() => updates++)
  app.setAppearance('dark')
  assert.equal(app.document.documentElement.dataset.theme, 'dark')
  assert.equal(app.document.documentElement.style.colorScheme, 'dark')
  assert.equal(app.meta.content, '#0B0F14')
  app.events.system()
  assert.equal(app.document.documentElement.dataset.theme, 'dark')
  app.setAppearance('bright')
  assert.equal(app.document.documentElement.dataset.theme, 'bright')
  assert.equal(app.meta.content, '#FFFFFF')
  app.setAppearance('light')
  assert.equal(app.getAppearance(), 'default', 'legacy "light" maps to default')
  assert.equal(app.document.documentElement.dataset.theme, 'default')
  assert.equal(updates, 3)
  unsubscribe()
  app.setAppearance('dark')
  assert.equal(updates, 3)
})
test('Auto follows live device changes including legacy media listeners', () => {
  for (const legacy of [false, true]) {
    const app = setup('light', legacy)
    app.setAppearance('auto')
    app.media.matches = true
    app.events.system()
    assert.equal(app.document.documentElement.dataset.theme, 'dark')
    app.media.matches = false
    app.events.system()
    assert.equal(app.document.documentElement.dataset.theme, 'default')
  }
})
test('cross-tab updates and cleared preferences stay synchronized', () => {
  const app = setup('light')
  app.save('dark')
  app.events.storage({ key: 'aio-theme' })
  assert.equal(app.getAppearance(), 'dark')
  assert.equal(app.document.documentElement.dataset.theme, 'dark')
  app.save(null)
  app.events.storage({ key: null })
  assert.equal(app.getAppearance(), 'default')
  app.save('system')
  app.events.storage({ key: 'aio-theme' })
  assert.equal(app.getAppearance(), 'auto', 'legacy "system" maps to auto')
})
test('manual appearance works when browser storage is blocked', () => {
  const app = setup(null, false, true)
  app.setAppearance('dark')
  assert.equal(app.document.documentElement.dataset.theme, 'dark')
})
