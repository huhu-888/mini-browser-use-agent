type Row = Record<string, unknown>
type Block = { type: 'text' | 'code'; text: string; language?: string }
const labels = new Map(Object.entries({
  note: '说明', problem: '问题', approach: '解题思路', complexity: '复杂度', example: '示例',
  code: '代码', answer: '回答', summary: '摘要', result: '结果', output: '输出', text: '正文',
  title: '标题', description: '描述', message: '消息', data: '数据', items: '条目', extracted: '提取结果',
  list: '列表', price: '价格', name: '名称', author: '作者', books: '图书', url: '链接', count: '数量',
  rating: '评分', date: '日期', status: '状态', currency: '货币', amount: '金额', quantity: '数量' }))
const pageKey = /^(?:page[ _-]?(\d+)|第\s*(\d+)\s*页)$/i
export function fieldLabel(key: string) {
  const page = pageKey.exec(key)
  return page ? '第 ' + (page[1] ?? page[2]) + ' 页' : labels.get(key) ?? key
}
function isRow(value: unknown): value is Row {
  return !!value && typeof value === 'object' && !Array.isArray(value) && Object.keys(value).length > 0
}
// 一组有相同结构的短记录才适合做表格，长答案及代码沿用单栏排版。
function records(name: string, items: Row[] | null | '') {
  const rows = items ? items.slice(0, 100) : []
  const columns = Object.keys(rows[0] ?? {})
  const compact = rows.length > 1 && columns.length <= 4 && columns.every(k => k.length <= 20)
    && rows.every(row => Object.keys(row).length === columns.length && columns.every(k => {
      if (!Object.hasOwn(row, k)) return false
      const cell = row[k]
      const maxLength = /^(title|name|书名|标题)$/i.test(k) ? 160 : 48
      return cell == null || (typeof cell !== 'object' && String(cell).length <= maxLength
        && !/[\r\n]|```/.test(String(cell)) && !codeField.test(k))
    }))
  return { name, items, rows, columns: compact ? columns : [], total: items?.length ?? 0 }
}
export type RecordPage = ReturnType<typeof records>

export function resultLayout(value: unknown) {
  const fields: [string, unknown][] = []
  const groups: RecordPage[][] = []
  const pages: RecordPage[] = []
  const entries = isRow(value) ? Object.entries(value) : [['', value] as [string, unknown]]
  for (const [name, item] of entries) {
    const numbered = pageKey.test(name)
    if ((Array.isArray(item) && item.every(isRow)) || (numbered && (item === null || item === ''))) {
      const page = records(name, item)
      if (!numbered) groups.push([page])
      else {
        if (!pages.length) groups.push(pages)
        pages.push(page)
      }
    } else fields.push([name, item])
  }
  const index = (page: RecordPage) => Number(page.name.match(/\d+/)?.[0])
  pages.sort((a, b) => index(a) - index(b))
  fields.sort(([a], [b]) => Number(b === 'note') - Number(a === 'note'))
  return { fields, groups }
}

// 只调整展示对齐方式，保留原始币种、尾零和数据类型。
export function numericColumn(page: RecordPage, key: string) {
  const values = page.rows.map(row => row[key]).filter(v => v != null && v !== '')
  return values.length > 0 && values.every(v => typeof v === 'number' ||
    (typeof v === 'string' && /^[-+]?\p{Sc}?\s*\d[\d,]*(?:\.\d+)?%?$/u.test(v)))
}
// 使用文本节点高亮，不把来自网页的值拼成 HTML，不改变复制时的原文。
export function jsonTokens(text: string) {
  const pattern = /"(?:\\.|[^"\\])*"|-?\d+(?:\.\d+)?(?:[Ee][+-]?\d+)?|true|false|null/g
  const tokens: { text: string; type?: string }[] = []
  let offset = 0
  for (const match of text.matchAll(pattern)) {
    const start = match.index!, value = match[0]
    if (start > offset) tokens.push({ text: text.slice(offset, start) })
    offset = start + value.length
    const type = value.startsWith('"') ? (text[offset] === ':' ? 'key' : 'string')
      : /[-\d]/.test(value[0]) ? 'number' : 'literal'
    tokens.push({ text: value, type })
  }
  if (offset < text.length) tokens.push({ text: text.slice(offset) })
  return tokens
}
export const codeField = /^(?:(?:python|javascript|typescript|java|cpp|sql|html|css)(?:[_-]?code)?|code|source[_-]?code|代码)$/i
// Split fenced blocks as plain text. Results may include untrusted page content.
export function resultBlocks(key: string, value: unknown): Block[] {
  if (value === '') return [{ type: 'text', text: '未提取到内容' }]
  if (value != null && typeof value === 'object') {
    return [{ type: 'code', language: 'JSON', text: JSON.stringify(value, null, 2) }]
  }
  const text = String(value ?? '—')
  const blocks: Block[] = []
  let offset = 0
  for (const match of text.matchAll(/^`{3}([^\r\n`]*)\r?\n([\s\S]*?)\r?\n`{3}[ \t]*\r?$/gm)) {
    const before = text.slice(offset, match.index).trim()
    if (before) blocks.push({ type: 'text', text: before })
    blocks.push({ type: 'code', language: match[1].trim(), text: match[2] })
    offset = match.index! + match[0].length
  }
  if (!blocks.length && typeof value === 'string' &&
      (codeField.test(key) || /^(?:class [\w.]+[:(]|def \w+\(|(?:export )?function \w+\()/m.test(text))) {
    return [{ type: 'code', language: codeField.test(key) ? key.replace(/[_-]?code$/i, '') : '', text }]
  }
  const rest = text.slice(offset).trim()
  if (rest || !blocks.length) blocks.push({ type: 'text', text: rest || '—' })
  return blocks
}
// 兼容未提供 resultTruncated 的旧版响应，业务自带的同名字段不能单独作为截断凭据。
export function savedResult(value: unknown, truncated?: boolean) {
  const row = isRow(value) ? value : {}
  const length = typeof row.originalLength === 'number' && Number.isSafeInteger(row.originalLength)
    && row.originalLength > 0 ? row.originalLength : undefined
  const preview = typeof row.preview === 'string' ? row.preview : undefined
  const wrapper = row.truncated === true && length != null && (row.preview == null || preview != null)
    && Object.keys(row).every(key => ['truncated', 'originalLength', 'preview'].includes(key))
  const partial = truncated ?? wrapper
  const present = value != null && (typeof value !== 'object' || Object.keys(value).length > 0)
  const hasNote = typeof row.note === 'string' && row.note.trim().length > 0
  const summary = partial ? '仅保留部分结果' : !present ? '未返回结果' : hasNote ? '查看执行说明' : '已返回结果'
  return { partial, present, summary, length, preview }
}
// 导出原始键名与所有记录，避免把预览截断、显示标签或表格行数限制写进文件。
export function resultFile(value: unknown, truncated?: boolean): Blob | null {
  const saved = savedResult(value, truncated)
  if (!saved.present || saved.partial) return null
  return new Blob([JSON.stringify(value, null, 2)], { type: 'application/json;charset=utf-8' })
}
