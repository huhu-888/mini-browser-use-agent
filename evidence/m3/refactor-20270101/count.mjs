// 从仓库根目录执行。可传入另一个工作树根目录，复核同一路径下的源码。
import { readdirSync, readFileSync } from 'node:fs'
import { join, resolve } from 'node:path'

const root = resolve(process.argv[2] || '.')
const folders = [
  'apps/server/src/main/java/com/minibrowser/server/m3',
  'apps/web/src/views/M3',
  'apps/web/src/api/m3',
  'apps/web/src/composables/m3',
]

function measure(folder) {
  const base = join(root, folder)
  const files = readdirSync(base, { recursive: true }).filter(file =>
    !file.includes('__tests__') && /\.(java|ts|vue|css)$/.test(file))
  let physical = 0, nonblank = 0
  for (const file of files) {
    const source = readFileSync(join(base, file), 'utf8').replace(/\r/g, '').replace(/\n$/, '')
    physical += source ? source.split('\n').length : 0
    // 粗略去掉块注释、模板注释、整行双斜线注释和空白。该数字只用于辅助判断。
    const stripped = source.replace(/\/\*[\s\S]*?\*\//g, '').replace(/<!--[\s\S]*?-->/g, '')
    nonblank += stripped.split('\n').filter(line => line.trim() && !line.trim().startsWith('//')).length
  }
  return { folder, files: files.length, physical, nonblank }
}

const rows = folders.map(measure)
const sum = key => rows.reduce((acc, row) => acc + row[key], 0)
console.table([...rows, { folder: 'M3', files: sum('files'), physical: sum('physical'), nonblank: sum('nonblank') }])
