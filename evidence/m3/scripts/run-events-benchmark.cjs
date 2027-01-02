// 从仓库根目录执行。基线固定为本轮修改前的提交，使用当前工作区同一套 Vue、TypeScript。
const assert = require('node:assert/strict')
const { execFileSync } = require('node:child_process')
const { readFileSync } = require('node:fs')
const { createRequire } = require('node:module')
const { resolve } = require('node:path')
const web = createRequire(resolve('apps/web/package.json'))
const ts = web('typescript')
const vue = web('vue')
const baseline = '1f11200'
const limit = 200
global.window = { setTimeout, clearTimeout }

function load(before) {
  let pages
  const modules = {
    vue,
    '@/api/m3/http': { isAbortError: () => false },
    '@/api/m3/runs': { listRunEvents: async (_, { afterSeq }) => pages[afterSeq / limit] },
  }
  for (const name of ['runEventsLifecycle', 'useRunEvents']) {
    const file = 'apps/web/src/composables/m3/' + name + '.ts'
    const source = before ? execFileSync('git', ['show', baseline + ':' + file], { encoding: 'utf8' })
      : readFileSync(file, 'utf8')
    const { outputText } = ts.transpileModule(source, {
      compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    })
    const exports = {}
    new Function('require', 'exports', outputText)(key => modules[key], exports)
    modules['./' + name] = exports
  }
  return async input => {
    pages = input
    const scope = vue.effectScope()
    let publications = 0, slots = 0
    try {
      const start = performance.now()
      const stream = scope.run(() => {
        const api = modules['./useRunEvents'].useRunEvents(vue.ref('r'), { limit })
        vue.watch(api.events, events => {
          publications++
          slots += events.length
        }, { flush: 'sync' })
        return api
      })
      while (stream.loading.value) await Promise.resolve()
      const ms = performance.now() - start
      assert.equal(stream.error.value, null)
      assert.equal(stream.polling.value, false)
      assert.equal(stream.lastSeq.value, pages.length * limit)
      assert.equal(stream.events.value.length, pages.length * limit)
      assert.ok(stream.events.value.every((e, index) => e.seq === index + 1))
      return { ms, publications, slots }
    } finally {
      scope.stop()
    }
  }
}

async function main() {
  const versions = { before: load(true), after: load(false) }
  console.log({ baseline, node: process.version, limit })
  for (const [count, samples] of [[1, 151], [10, 61], [50, 31], [100, 21]]) {
    const pages = Array.from({ length: count }, (_, page) => ({
      runId: 'r', hasMore: page < count - 1, nextAfterSeq: (page + 1) * limit,
      items: Array.from({ length: limit }, (_, index) => ({
        runId: 'r', seq: page * limit + index + 1, step: page + 1,
        type: index === limit - 1 && page === count - 1 ? 'run.finished' : 'agent.action',
      })),
    }))
    const results = { before: [], after: [] }
    for (let i = -10; i < samples; i++) {
      const order = Object.keys(versions)
      if (i % 2) order.reverse()
      for (const key of order) {
        const sample = await versions[key](pages)
        if (i >= 0) results[key].push(sample)
      }
    }
    const median = rows => rows.sort((a, b) => a.ms - b.ms)[Math.floor(samples / 2)]
    console.log(JSON.stringify({ rows: count * limit, samples,
      before: median(results.before), after: median(results.after) }))
  }
}
main().catch(error => { console.error(error); process.exitCode = 1 })
