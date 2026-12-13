/**
 * 契约自检脚本（零依赖，Node 18+ 可跑）。
 * 校验 C1-C6 六条契约都在 openapi 文件中有对应声明，防止"冻结了但没落地"。
 * 另校验错误码容器：4xx/5xx 必须引用 ErrorBody、code 必填、码表与枚举一致。
 */
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'
// 与生成器共用同一份渲染实现与同一个降级阈值，避免「校验口径」和「生成口径」分叉。
import { renderTypes, MAX_INLINE_DEPTH } from './generate.mjs'

const here = dirname(fileURLToPath(import.meta.url))
const specPath = resolve(here, '../openapi/v0.1.json')
const readmePath = resolve(here, '../README.md')
const spec = JSON.parse(readFileSync(specPath, 'utf8'))

const fail = (msg) => {
  console.error(`[contracts] ${msg}`)
  process.exit(1)
}

const requiredContracts = ['C1', 'C2', 'C3', 'C4', 'C5', 'C6']
const declared = spec['x-contracts'] ?? {}
const missing = requiredContracts.filter((id) => !declared[id])

if (missing.length > 0) fail(`缺失契约声明: ${missing.join(', ')}`)

// 检查每个 operationId 唯一，避免生成客户端时方法名冲突
const operations = Object.values(spec.paths ?? {}).flatMap((item) =>
  Object.values(item).map((op) => op?.operationId).filter(Boolean),
)
const dupes = operations.filter((id, i) => operations.indexOf(id) !== i)
if (dupes.length > 0) fail(`operationId 重复: ${[...new Set(dupes)].join(', ')}`)

// ---- 错误码容器 ----
const schemas = spec.components?.schemas ?? {}

if (!schemas.ErrorBody) fail('缺少 ErrorBody schema')
if (!schemas.ErrorCode) fail('缺少 ErrorCode schema（错误码封闭枚举）')

// code 必须必填：全组按码分支，可选就等于没有分支依据
const requiredFields = schemas.ErrorBody.required ?? []
if (!requiredFields.includes('code')) {
  fail('ErrorBody.required 必须包含 code，否则生成的 TS 是 code?: ErrorCode，调用方只能按 HTTP 状态猜')
}

// 所有 4xx/5xx 必须 application/problem+json，且 body 必须是 ErrorBody 或其扩展，禁止 inline。
//
// 允许且只允许两种写法：
//   1) `$ref ErrorBody`               —— 普通错误，绝大多数接口用这个
//   2) `allOf[0] = $ref ErrorBody`    —— 扩展错误体，例如
//        ProfileConflictError = allOf[ ErrorBody, { profileId/currentVersion/profileStatus... } ]
//      这是"不污染公共 ErrorBody 又必须带码"的唯一合规解（M1 锁死 ErrorBody 字段，
//      而 C5/C2 的 409 需要额外字段；若把 Profile 字段塞进 ErrorBody，M1/M2/M4 全跟着变胖）。
//
// 为什么必须认第二种：C5 的 createSession / loadProfile / updateProfileStorage 三个 409
// 都用 ProfileConflictError。只认第一种的话，C5 一合进 main 就会把 main 的 CI 打红，
// 而红的原因不是 C5 写错了，是本脚本规则过窄。2026-12-08 七审实测踩到。
//
// 为什么 allOf 必须 >= 2 项：只有一项就是纯包装，应该直接 `$ref ErrorBody`；
// 挡住"包一层 allOf 绕过检查"的写法。allOf 是交集，ErrorBody.required=[code] 在任何
// 情况下都仍然生效，所以放宽到 allOf 不会让"code 可选"混进来。
const badErrors = []
// 从 `#/components/schemas/X` 取回 X 的定义；不是内部引用则返回 null
const derefLocal = (schema) => {
  const ref = schema?.$ref ?? ''
  const m = ref.match(/^#\/components\/schemas\/([^/]+)$/)
  return m ? (schemas[m[1]] ?? null) : null
}
// 判定：ErrorBody 本身，或"以 ErrorBody 为首项的多项 allOf"扩展体
const errorBodyExt = (schema) => {
  if ((schema?.$ref ?? '').endsWith('/ErrorBody')) return true
  // 解引用一层：`$ref ProfileConflictError` → 看 ProfileConflictError 的形状
  const target = derefLocal(schema) ?? schema
  const allOf = target?.allOf
  if (Array.isArray(allOf) && allOf.length >= 2) {
    return (allOf[0]?.$ref ?? '').endsWith('/ErrorBody')
  }
  return false
}
for (const item of Object.values(spec.paths ?? {})) {
  for (const [method, op] of Object.entries(item)) {
    if (!['get', 'post', 'put', 'patch', 'delete'].includes(method)) continue
    for (const [status, resp] of Object.entries(op.responses ?? {})) {
      if (!/^[45]\d{2}$/.test(status)) continue
      const media = resp.content?.['application/problem+json']
      if (!media) {
        badErrors.push(`${op.operationId} ${status} 未使用 application/problem+json`)
        continue
      }
      if (!errorBodyExt(media.schema)) {
        badErrors.push(
          `${op.operationId} ${status} 的 schema 既不是 $ref ErrorBody，也不是 allOf[0]=ErrorBody 的扩展体（禁止 inline）`,
        )
      }
    }
  }
}
if (badErrors.length > 0) fail(`错误响应不合规:\n  - ${badErrors.join('\n  - ')}`)

// 枚举值：kebab-case + 唯一
const codes = schemas.ErrorCode.enum ?? []
if (codes.length === 0) fail('ErrorCode.enum 为空')
const KEBAB = /^[a-z][a-z0-9]*(-[a-z0-9]+)*$/
const badNames = codes.filter((c) => !KEBAB.test(c))
if (badNames.length > 0) fail(`ErrorCode 不合命名规则（要求 kebab-case）: ${badNames.join(', ')}`)
const dupCodes = codes.filter((c, i) => codes.indexOf(c) !== i)
if (dupCodes.length > 0) fail(`ErrorCode 重复: ${[...new Set(dupCodes)].join(', ')}`)

// 每个码必须在 README 码表里有一行说明（新增码必须写"客户端该做什么"）
const readme = readFileSync(readmePath, 'utf8')
const tableStart = readme.indexOf('### 码表')
if (tableStart < 0) fail('README.md 缺少「### 码表」小节')
const table = readme.slice(tableStart)
const documented = new Set(
  [...table.matchAll(/^\|\s*`([a-z][a-z0-9-]*)`\s*\|/gm)].map((m) => m[1]),
)
const undocumented = codes.filter((c) => !documented.has(c))
if (undocumented.length > 0) fail(`ErrorCode 有码但 README 码表无说明: ${undocumented.join(', ')}`)
const phantom = [...documented].filter((c) => !codes.includes(c))
if (phantom.length > 0) fail(`README 码表写了但 ErrorCode 枚举里没有: ${phantom.join(', ')}`)

// ---- C3 事件码：TaskEvent.errorCode 是三套值域的并集 ----
//
// 为什么是 `type:string + nullable + enum` 而不是 `oneOf`：
//   1) `oneOf` 只在 OAS 3.1 配 if/then 才能表达「type 与值域绑定」，3.0 表达不了，
//      所以两支/三支 oneOf 都只是类型联合，不比 enum 多说一句「哪个 type 用哪套」；
//   2) 两支 oneOf 会直接丢第三套（C5 的 profile 三码），是唯一真会打断
//      run.waiting_config 的写法，已写进 CHANGELOG 的被否方案；
//   3) Java 侧（openapi-generator 3.0.3）对 oneOf 支持弱，容器上的 nullable 常被
//      忽略或包成 JsonNullable；enum + nullable 是 3.0 标准组合，两边生成器都稳。
//
// 代价是值复制：RunFailReason / StepErrorCode 加码后并集不会自动跟着变。
// 所以下面用断言机械焊死，不靠人记。
const taskEventCode = schemas.TaskEvent?.properties?.errorCode
if (!taskEventCode) fail('TaskEvent 缺少 errorCode 字段')
if (!Array.isArray(taskEventCode.enum)) {
  fail('TaskEvent.errorCode 必须是 enum（3 套值域并集），裸 type:string 会让前端拼错一个字母就静默丢事件')
}
const C3_UPPER = [...(schemas.RunFailReason?.enum ?? []), ...(schemas.StepErrorCode?.enum ?? [])]
// C5 的 profile 三码：只在 ErrorCode 里存在时纳入要求，保证本分支不依赖 C5 先合
const C5_PROFILE_EVENT_CODES = ['profile-version-conflict', 'profile-not-verified', 'profile-login-required']
const profileEventCodes = codes.filter((c) => C5_PROFILE_EVENT_CODES.includes(c))
const mustCover = [...new Set([...C3_UPPER, ...profileEventCodes])]
// 顺序有意为之：先报「写错/重复」这种诊断性错误，再报「少同步」的覆盖缺失。
// 反过来会让一个错字被淹没在「少了 19 个」的长列表里。
const dupEventCodes = taskEventCode.enum.filter((c, i) => taskEventCode.enum.indexOf(c) !== i)
if (dupEventCodes.length > 0) fail(`TaskEvent.errorCode.enum 有重复值: ${[...new Set(dupEventCodes)].join(', ')}`)
const knownEventCodes = new Set([...codes, ...C3_UPPER])
const unknownEventCodes = taskEventCode.enum.filter((c) => !knownEventCodes.has(c))
if (unknownEventCodes.length > 0) {
  fail(`TaskEvent.errorCode.enum 有不认识的码: ${unknownEventCodes.join(', ')}——既不在 ErrorCode 也不在 RunFailReason/StepErrorCode`)
}
const lostEventCodes = mustCover.filter((c) => !taskEventCode.enum.includes(c))
if (lostEventCodes.length > 0) {
  fail(`TaskEvent.errorCode.enum 少了 ${lostEventCodes.join(', ')}——RunFailReason/StepErrorCode 加码后没同步`)
}
// 两套大写枚举必须互斥：有重叠值就分不清是「终态原因」还是「观察失败原因」
const overlapEventCodes = (schemas.RunFailReason?.enum ?? []).filter((v) =>
  (schemas.StepErrorCode?.enum ?? []).includes(v),
)
if (overlapEventCodes.length > 0) {
  fail(`RunFailReason 与 StepErrorCode 有重叠值: ${overlapEventCodes.join(', ')}——两套必须互斥`)
}

// ---- C3 任务来源：TaskSource 三值，三个消费点必须 $ref 同一处 ----
//
// 为什么焊死：这个枚举有三方消费（M5 传 WORKFLOW、C6 传 EVAL、前端按值打标记）。
// 一旦有人在某个 schema 里内联复制一份值域，改一处漏一处，前端 tag 就静默错，
// 而错法是"全显示 MANUAL"这种不报错的错——最容易漏到最后。
// 所以只允许 $ref 到 components.schemas.TaskSource 这一个定义。
const TASK_SOURCE_VALUES = ['MANUAL', 'WORKFLOW', 'EVAL']
const taskSource = schemas.TaskSource
if (!taskSource) fail('缺少 TaskSource schema——M5/C6 都要靠它在 POST /runs 声明任务来源')
if (!Array.isArray(taskSource.enum)) fail('TaskSource 必须是 enum（MANUAL|WORKFLOW|EVAL），裸 string 等于没约束')
const tsUnknown = taskSource.enum.filter((v) => !TASK_SOURCE_VALUES.includes(v))
if (tsUnknown.length > 0) {
  fail(`TaskSource 有不认识的取值: ${tsUnknown.join(', ')}——只允许 MANUAL|WORKFLOW|EVAL`)
}
const tsMissing = TASK_SOURCE_VALUES.filter((v) => !taskSource.enum.includes(v))
if (tsMissing.length > 0) {
  fail(`TaskSource 少了 ${tsMissing.join(', ')}——M5 按 WORKFLOW、C6 按 EVAL 提交，少一个就有一方传不进来`)
}
for (const name of ['RunTaskRequest', 'TaskSummary', 'TaskDetail']) {
  const schema = schemas[name]
  const field = schema?.properties?.source
  if (!field) fail(`${name} 缺少 source 字段`)
  if (!(field.$ref ?? '').endsWith('/TaskSource')) {
    fail(`${name}.source 必须是 $ref TaskSource，不许内联复制值域（内联必漂移）`)
  }
  // 不许进 required：老客户端不传、库里老行没这一列。进了 required 就是 400 + 前端编译红。
  if ((schema.required ?? []).includes('source')) {
    fail(`${name}.source 不许进 required——不传按 MANUAL 才是兼容写法`)
  }
}

// ---- security scheme 引用：op 上点到的名字必须在 securitySchemes 里定义 ----
//
// 为什么焊死：2026-12-12 审《跨模块契约基线》时发现 `security: [{ serviceAuth: [] }]`
// 是悬空引用——securitySchemes 只有 bearerAuth，这个名字谁都没定义。当时 check.mjs
// 全绿，因为它只看错误体、码表、事件码，从来没看过 security。悬空的后果不是「文档
// 不好看」：生成的客户端不知道凭据怎么带，实现方只能自造 header 名，最后两边对不上，
// 而这种错不报错、不崩，只在联调时表现为 401 一片。
//
// 反过来也查一类真事故：服务间接口误用 bearerAuth。`observations` / `redeem` 会改
// Profile 状态、吐登录态密文，一旦接受用户 JWT，任何登录用户都能冒充内部模块。
const securitySchemes = spec.components?.securitySchemes ?? {}
const OPERATIONS_WITH_SECURITY = Object.entries(spec.paths ?? {}).flatMap(([path, item]) =>
  Object.entries(item)
    .filter(([method]) => ['get', 'post', 'put', 'patch', 'delete'].includes(method))
    .map(([method, op]) => ({ where: `${method.toUpperCase()} ${path}`, op })),
)
const danglingSchemes = OPERATIONS_WITH_SECURITY.flatMap(({ where, op }) =>
  (op.security ?? []).flatMap((req) =>
    Object.keys(req)
      .filter((name) => !securitySchemes[name])
      .map((name) => `${where} → ${name}（securitySchemes 里没有）`),
  ),
)
if (danglingSchemes.length > 0) {
  fail(`security 引用了未定义的 scheme:\n  - ${danglingSchemes.join('\n  - ')}`)
}

// 服务间接口白名单：只允许 serviceAuth，且不许同时挂 bearerAuth。
// 新增服务间接口时把 operationId 加进来，并同时确认它不读 X-Project-Id。
const SERVICE_ONLY_OPS = ['reportProfileObservation', 'redeemStorageRef']
const wrongServiceAuth = OPERATIONS_WITH_SECURITY.flatMap(({ where, op }) => {
  if (!SERVICE_ONLY_OPS.includes(op.operationId)) return []
  const names = (op.security ?? []).flatMap((req) => Object.keys(req))
  const problems = []
  if (!names.includes('serviceAuth')) {
    problems.push(`${op.operationId}（${where}）必须用 serviceAuth，服务间接口不许走用户 JWT`)
  }
  if (names.includes('bearerAuth')) {
    problems.push(`${op.operationId}（${where}）不许同时挂 bearerAuth——用户凭据能冒充内部模块写状态`)
  }
  return problems
})
if (wrongServiceAuth.length > 0) fail(`服务间接口鉴权不合规:\n  - ${wrongServiceAuth.join('\n  - ')}`)

// 反向：白名单是双向闸门，凡挂了 serviceAuth 的 op 都必须在白名单里。
//
// 为什么只查一个方向不够：上面那条查「白名单内的接口必须用 serviceAuth」，管的是
// 「该用的没用」；反过来「不该用的用了」它一句话都不说——任何人往普通用户接口上
// 加一个 serviceAuth，CI 全绿，而生成客户端会同时吐出两种凭据注入方式，实现方按
// 哪个都说得通，最后联通时表现为「用服务令牌能读别人的数据」。这条断言把白名单变
// 成闭集：新加服务间接口必须同时改 SERVICE_ONLY_OPS，改不动就说明它本不该用服务令牌。
const OUTSIDE_WHITELIST_SERVICE_AUTH = OPERATIONS_WITH_SECURITY.flatMap(({ where, op }) => {
  if (SERVICE_ONLY_OPS.includes(op.operationId)) return []
  const names = (op.security ?? []).flatMap((req) => Object.keys(req))
  if (!names.includes('serviceAuth')) return []
  return [`${op.operationId}（${where}）挂了 serviceAuth，但不在 SERVICE_ONLY_OPS 白名单里`]
})
if (OUTSIDE_WHITELIST_SERVICE_AUTH.length > 0) {
  fail(
    `serviceAuth 只能用于白名单内的服务间接口，其余一律用 bearerAuth:\n  - ${OUTSIDE_WHITELIST_SERVICE_AUTH.join('\n  - ')}\n  若确属服务间接口，请把 operationId 加进 SERVICE_ONLY_OPS，并确认它不读 X-Project-Id`,
  )
}

// ---- 生成物同步：src/types.ts 必须等于「用真源重新生成」的结果 ----
//
// 为什么必须逐字比：这是本周唯一反复出现的事故类型。12-09 C5 那份 patch 改完忘了跑
// gen:types，类型结构是对的、description 是旧的；今天并入 C5 的 7 条 path 时同样是
// 先改 JSON、后补跑。人记不住这一步，但脚本记得。
//
// 比对用的必须是 generate.mjs 导出的同一个函数，不能在 check 里另写一套解析——
// 两套实现一旦分叉，红绿灯本身就不可信了。
const typesPath = resolve(here, '../src/types.ts')
const typesText = readFileSync(typesPath, 'utf8')
const expectedTypes = renderTypes(spec)
if (typesText !== expectedTypes) {
  const got = typesText.split('\n')
  const want = expectedTypes.split('\n')
  let i = 0
  while (i < Math.max(got.length, want.length) && got[i] === want[i]) i += 1
  fail(
    `src/types.ts 与真源不同步（第 ${i + 1} 行起）——先跑 npm run gen:types\n` +
      `  已提交: ${(got[i] ?? '<文件结束>').trim().slice(0, 100)}\n` +
      `  应为  : ${(want[i] ?? '<文件结束>').trim().slice(0, 100)}`,
  )
}

// ---- 生成结果里不许出现静默降级 ----
//
// generate.mjs 有两条降级路径，都会让「契约写得很清楚」变成「TS 里是个黑盒」，而且不报错：
//   1) inlineObject：内联对象没有任何 properties，或嵌套深度超过 MAX_INLINE_DEPTH
//      → Record<string, unknown>
//   2) tsType 兜底：没有 $ref/oneOf/allOf/enum/type/properties 可认
//      → unknown
// 降级本身不是错——契约允许自由 JSON。错的是**悄悄发生**：所以只放行契约里显式写了
// additionalProperties: true 的（TaskEvent.payload、RunDetail.result 那两处），
// 其余任何一处降级都必须先在这里登记，逼人回去看契约到底想表达什么。
//
// 注意也不支持「类型化 additionalProperties」（additionalProperties: {$ref: X}）：
// 生成器目前只会吐 Record<string, unknown>，真需要类型化 map 就先把它提到 components 里。
const degraded = []
const scanSchema = (node, where, depth) => {
  if (!node || typeof node !== 'object' || node.$ref) return
  if (Array.isArray(node.oneOf) && node.oneOf.length > 0) {
    node.oneOf.forEach((d, i) => scanSchema(d, `${where}.oneOf[${i}]`, depth + 1))
    return
  }
  if (Array.isArray(node.allOf) && node.allOf.length > 0) {
    node.allOf.forEach((d, i) => scanSchema(d, `${where}.allOf[${i}]`, depth + 1))
    return
  }
  if (Array.isArray(node.enum) && node.enum.length > 0) return
  if (node.type === 'array') {
    scanSchema(node.items, `${where}[]`, depth + 1)
    return
  }
  if (node.type === 'object' || node.properties) {
    const props = node.properties ?? {}
    if (Object.keys(props).length === 0) {
      if (node.additionalProperties !== true) {
        degraded.push(`${where}：空对象且没写 additionalProperties: true → Record<string, unknown>`)
      }
      return
    }
    if (depth > MAX_INLINE_DEPTH) {
      degraded.push(
        `${where}：内联嵌套超过 ${MAX_INLINE_DEPTH} 层 → Record<string, unknown>（提到 components 里单独定义）`,
      )
      return
    }
    for (const [field, def] of Object.entries(props)) {
      scanSchema(def, `${where}.${field}`, depth + 1)
    }
    return
  }
  if (['integer', 'number', 'boolean', 'string'].includes(node.type)) return
  degraded.push(`${where}：缺 type/properties/$ref，生成器只能给 unknown`)
}
for (const [name, schema] of Object.entries(schemas)) scanSchema(schema, name, 0)
if (degraded.length > 0) {
  fail(`生成结果会静默降级成 unknown 的地方:\n  - ${degraded.join('\n  - ')}`)
}

console.log(
  `[contracts] OK — ${requiredContracts.length} 条契约，${operations.length} 个操作，` +
    `${Object.keys(schemas).length} 个 schema，${codes.length} 个错误码（均已写明客户端动作），` +
    `TaskEvent.errorCode 覆盖 ${mustCover.length} 个事件码`,
)
