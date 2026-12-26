// 生成一份 worker 真能解开的 C5 密文，格式按 ProfileCipher：nonce(12) || ciphertext || tag(16)。
// 用法：node _make_cipher.js <PROFILE_KEY_V1 的 base64>
// 输出两行：密文 base64、密文字节的 sha256 hex。
// 密钥只从 argv 读，绝不打印。
const crypto = require('crypto')

const key = Buffer.from(process.argv[2], 'base64')
if (key.length !== 32) {
  console.error(`密钥解码后是 ${key.length} 字节，AES-256 要求 32 字节`)
  process.exit(2)
}

// 一份最小的合法 Playwright storageState，worker 解出来要能 setStorageState 通过
const state = {
  cookies: [],
  origins: [
    {
      origin: 'https://example.com',
      localStorage: [{ name: 'm2_regress', value: 'ok' }],
    },
  ],
}

const plain = Buffer.from(JSON.stringify(state), 'utf8')
const nonce = crypto.randomBytes(12)
const enc = crypto.createCipheriv('aes-256-gcm', key, nonce)
const ct = Buffer.concat([enc.update(plain), enc.final()])
const tag = enc.getAuthTag()
const out = Buffer.concat([nonce, ct, tag])

console.log(out.toString('base64'))
console.log(crypto.createHash('sha256').update(out).digest('hex'))
