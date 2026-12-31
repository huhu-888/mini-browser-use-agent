type Row = Record<string, unknown>
type Block = { type: 'text' | 'code'; text: string; language?: string }

const labels = new Map(Object.entries({
  note: '说明', problem: '问题', approach: '解题思路', complexity: '复杂度', example: '示例',
  code: '代码', answer: '回答', summary: '摘要', result: '结果', output: '输出', text: '正文',
  title: '标题', description: '描述', message: '消息', data: '数据', items: '条目',
}))

export function fieldLabel(key: string) {
  return labels.get(key) ?? key
}

function isRow(value: unknown): value is Row {
  return !!value && typeof value === 'object' && !Array.isArray(value) && Object.keys(value).length > 0
}

// Only comparable rows belong in a table. A single answer reads top to bottom.
export function resultLayout(value: unknown) {
  const root: Row = isRow(value) ? value : {}
  const key = ['items', 'list', 'data', 'extracted'].find(k => Array.isArray(root[k]) && root[k].length)
  const items = Array.isArray(value) ? value : key ? root[key] : null
  const rows = Array.isArray(items) && items.every(isRow) ? items.slice(0, 100) : []
  const fields = Object.entries(root).filter(([k]) => !rows.length || k !== key)
  fields.sort(([a], [b]) => Number(b === 'note') - Number(a === 'note'))
  const columns = Object.keys(rows[0] ?? {})
  const compact = rows.length > 1 && columns.length <= 4 && columns.every(k => k.length <= 20)
    && rows.every(row => Object.keys(row).length === columns.length && columns.every(k => {
      if (!Object.hasOwn(row, k)) return false
      const cell = row[k]
      return cell == null || (typeof cell !== 'object' && String(cell).length <= 48
        && !/[\r\n]|```/.test(String(cell)) && !codeField.test(k))
    }))
  return { fields, rows, columns: compact ? columns : [], total: Array.isArray(items) ? items.length : 0 }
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

/** 导出原始键名与所有记录，避免把预览截断、显示标签或表格行数限制写进文件。 */
export function resultFile(value: unknown, truncated?: boolean): Blob | null {
  const saved = savedResult(value, truncated)
  if (!saved.present || saved.partial) return null
  return new Blob([JSON.stringify(value, null, 2)], { type: 'application/json;charset=utf-8' })
}
