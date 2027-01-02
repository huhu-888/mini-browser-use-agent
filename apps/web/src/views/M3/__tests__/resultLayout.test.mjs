import assert from 'node:assert/strict'
import { after, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'

const server = await createServer({
  root: fileURLToPath(new URL('../../../..', import.meta.url)),
  configFile: fileURLToPath(new URL('../../../../vite.config.ts', import.meta.url)),
  appType: 'custom',
  logLevel: 'error',
  server: { middlewareMode: true, hmr: false },
})
after(() => server.close())
const { fieldLabel, jsonTokens, numericColumn, resultLayout, resultBlocks, resultFile } =
  await server.ssrLoadModule('/src/views/M3/resultLayout.ts')
const firstPage = result => resultLayout(result).groups[0][0]

test('导出保留原始键名、空字符串、嵌套值与第 101 条数据，拒绝截断和空结果', async () => {
  const result = { title: '中文 "标题"\n', heading: '', items: Array.from({ length: 101 }, (_, id) => ({ id, ok: false, x: null })) }
  const file = resultFile(result)
  assert.match(file.type, /^application\/json/)
  assert.deepEqual(JSON.parse(await file.text()), result)
  assert.equal(resultBlocks('heading', '')[0].text, '未提取到内容')
  for (const value of [null, {}, [], { truncated: true, preview: 'a', originalLength: 4099 }]) {
    assert.equal(resultFile(value), null)
  }
  assert.equal(resultFile(result, true), null)
})

test('a single answer is never squeezed into table cells', () => {
  const code = 'def sum(a, b):\n    return a + b\n'
  const result = { problem: 'Sum', approach: 'addition', python_code: code }
  assert.deepEqual(resultLayout(result).fields, Object.entries(result))
  assert.deepEqual(firstPage({ items: [result] }).columns, [])
  assert.deepEqual(resultBlocks('python_code', code), [{ type: 'code', language: 'python', text: code }])
})

test('compact records keep their table, extra fields and original order', () => {
  const items = [{ title: 'Book', price: 0 }, { price: null, title: 'Other' }]
  const { fields, groups } = resultLayout({ summary: 'Two books', items })
  const { rows, columns } = groups[0][0]
  assert.deepEqual(fields, [['summary', 'Two books']])
  assert.deepEqual(columns, ['title', 'price'])
  assert.deepEqual(rows, items)
})

test('long, multiline, code, nested and incompatible rows use sections', () => {
  for (const row of [{ text: '书'.repeat(60) }, { text: 'A\nB' }, { code: 'x=1' }, { meta: { price: 1 } },
    { a: 1, b: 2, c: 3, d: 4, e: 5 }]) {
    assert.deepEqual(firstPage({ extracted: [row, row] }).columns, [])
  }
  assert.deepEqual(firstPage([{ a: 1 }, { b: 2 }]).columns, [])
  assert.equal(firstPage({ list: Array(101).fill({ price: 1 }) }).rows.length, 100)
})

test('分页字段按页码排序，不虚构缺页，不丢弃空页、独立表格或说明', async () => {
  const books = Array.from({ length: 20 }, (_, i) => ({ title: '书 ' + i, price: '£50.10' }))
  const result = { page10: null, page2: [], extra: false, page1: books, note: '仅收录第 1 页的图书',
    authors: [{ name: 'A' }, { name: 'B' }] }
  const { fields, groups } = resultLayout(result)
  assert.deepEqual(fields, [['note', result.note], ['extra', false]])
  assert.equal(groups.length, 2)
  assert.deepEqual(groups[0].map(p => [fieldLabel(p.name), p.total]), [['第 1 页', 20], ['第 2 页', 0], ['第 10 页', 0]])
  assert.deepEqual(groups[0][0].columns, ['title', 'price'])
  assert.equal(groups[0][2].items, null)
  assert.deepEqual(groups[1][0].rows, result.authors)
  assert.equal(numericColumn(groups[0][0], 'price'), true)
  assert.equal(numericColumn(groups[0][0], 'title'), false)
  assert.deepEqual(JSON.parse(await resultFile(result).text()), result)
})

test('保留混合数组、普通对象和非数组分页内容，不误当作空表', () => {
  const value = { page1: ['A', null, { a: 1 }], page2: '未获取', meta: { source: 'example' } }
  assert.deepEqual(resultLayout(value).fields, Object.entries(value))
  assert.deepEqual(resultLayout(value).groups, [])
  assert.deepEqual(firstPage({ page_1: [{ price: 0 }, { price: null }] }).columns, ['price'])
  assert.equal(fieldLabel('page_1'), '第 1 页')
  const [pages] = resultLayout({ page10: null, '第 2 页': '', page_1: [] }).groups
  assert.deepEqual(pages.map(p => p.items), [[], '', null])
})

test('较长的单行标题可在表内换行，价格为空或是说明文字时不强制数字格式', () => {
  const page = firstPage({ books: [{ title: '长标题'.repeat(24), price: '£9.00' }, { title: 'B', price: '暂无' }] })
  assert.deepEqual(page.columns, ['title', 'price'])
  assert.equal(numericColumn(page, 'price'), false)
  assert.equal(numericColumn(firstPage([{ price: null }, { price: '' }]), 'price'), false)
})

test('JSON 语法着色保留换行、转义、数字和来自页面的 HTML 原文', () => {
  const raw = JSON.stringify({ 'a"b': 'hello\n"<script>alert(1)</script>', price: -1e-9, x: null, y: true }, null, 2)
  const tokens = jsonTokens(raw)
  assert.equal(tokens.map(t => t.text).join(''), raw)
  assert.deepEqual(tokens.filter(t => t.type).map(t => t.type),
    ['key', 'string', 'key', 'number', 'key', 'literal', 'key', 'literal'])
})

test('fenced source and adjacent text are kept separate without interpreting HTML', () => {
  const value = '输入\n```html\n  <script>test()</script>\n```\n输出'
  assert.deepEqual(resultBlocks('answer', value), [
    { type: 'text', text: '输入' },
    { type: 'code', language: 'html', text: '  <script>test()</script>' },
    { type: 'text', text: '输出' },
  ])
})
