import { createServer } from 'node:http'

const port = Number(process.env.STUB_PORT ?? 8081)
const expectedAuthorization = `Bearer ${process.env.STUB_API_KEY ?? 'dummy-local-key'}`
const chunkDelayMs = Number(process.env.STUB_CHUNK_DELAY_MS ?? 20)

let requests = 0
let active = 0
let completed = 0
let cancelled = 0

const server = createServer((request, response) => {
  if (request.method === 'GET' && request.url === '/health') {
    return json(response, 200, { status: 'ok' })
  }
  if (request.method === 'GET' && request.url === '/__admin/state') {
    return json(response, 200, { requests, active, completed, cancelled })
  }
  if (request.method === 'POST' && request.url === '/__admin/reset') {
    if (active !== 0) {
      return json(response, 409, { error: 'active_requests' })
    }
    requests = 0
    completed = 0
    cancelled = 0
    return json(response, 200, { status: 'reset' })
  }
  if (request.method !== 'POST' || request.url !== '/chat/completions') {
    return json(response, 404, { error: 'not_found' })
  }
  if (request.headers.authorization !== expectedAuthorization) {
    return json(response, 401, { error: 'unauthorized' })
  }

  requests++
  readBody(request, 128 * 1024)
    .then((body) => {
      let payload
      try {
        payload = JSON.parse(body)
      } catch {
        return json(response, 400, { error: 'invalid_json' })
      }
      if (
        payload.stream !== true ||
        payload.model !== 'deepseek-flash' ||
        !Number.isInteger(payload.max_tokens) ||
        payload.max_tokens < 1 ||
        payload.max_tokens > 4096 ||
        Object.hasOwn(payload, 'max_completion_tokens') ||
        payload.thinking?.type !== 'disabled' ||
        !Array.isArray(payload.messages)
      ) {
        return json(response, 400, { error: 'invalid_request' })
      }
      const users = payload.messages.filter((message) => message.role === 'user')
      if (users.length === 0 || typeof users.at(-1).content !== 'string') {
        return json(response, 400, { error: 'missing_user' })
      }

      active++
      let finished = false
      let settled = false
      const settle = () => {
        if (!settled) {
          settled = true
          active = Math.max(0, active - 1)
        }
      }
      response.on('close', () => {
        if (!finished) {
          cancelled++
        }
        settle()
      })
      response.writeHead(200, {
        'Content-Type': 'text/event-stream',
        'Cache-Control': 'no-store',
        Connection: 'keep-alive',
      })
      response.write(': keep-alive\n\n')

      const question = users.at(-1).content
      const historyCount = Math.max(0, users.length - 1)
      const promptTokens = 7 + historyCount * 4
      const ragRequest = question.startsWith(
        'Answer using only the supplied evidence.',
      )
      const answer = ragRequest
        ? 'Grounded synthetic Stub answer [1].'
        : historyCount === 0
          ? `Stub response to: ${question}`
          : `Stub response to: ${question} | history=${historyCount}`
      const shouldHoldForCancellation = question.startsWith(
        'Synthetic Stub response that should stop',
      )
      const codePoints = Array.from(answer)
      const chunks = []
      for (let index = 0; index < codePoints.length; index += 32) {
        chunks.push(codePoints.slice(index, index + 32).join(''))
      }

      sendData(response, chunk(null))
      let index = 0
      const timer = setInterval(() => {
        if (response.destroyed) {
          clearInterval(timer)
          return
        }
        if (index < chunks.length) {
          sendData(response, chunk(chunks[index++]))
          if (shouldHoldForCancellation && index >= 2) {
            clearInterval(timer)
          }
          return
        }
        clearInterval(timer)
        sendData(
          response,
          chunk('', 'stop', {
            prompt_tokens: promptTokens,
            completion_tokens: chunks.length,
            total_tokens: promptTokens + chunks.length,
            prompt_cache_hit_tokens: 0,
            prompt_cache_miss_tokens: promptTokens,
            prompt_tokens_details: {
              cached_tokens: 0,
            },
          }),
        )
        sendData(response, '[DONE]')
        finished = true
        completed++
        settle()
        response.end()
      }, chunkDelayMs)
    })
    .catch((error) => {
      if (!response.headersSent) {
        json(response, error.statusCode ?? 400, { error: 'invalid_request' })
      }
      response.destroy()
    })
})

server.listen(port, '0.0.0.0')

function chunk(content, finishReason = null, usage = undefined) {
  const value = {
    id: 'chatcmpl-deepseek-stub',
    object: 'chat.completion.chunk',
    created: 1,
    model: 'deepseek-flash',
    choices: [
      {
        index: 0,
        delta: content === null ? { role: 'assistant' } : { content },
        finish_reason: finishReason,
      },
    ],
  }
  if (usage) {
    value.usage = usage
  }
  return JSON.stringify(value)
}

function sendData(response, data) {
  response.write(`data: ${data}\n\n`)
}

function json(response, status, body) {
  const value = JSON.stringify(body)
  response.writeHead(status, {
    'Content-Type': 'application/json',
    'Content-Length': Buffer.byteLength(value),
    'Cache-Control': 'no-store',
  })
  response.end(value)
}

function readBody(request, limit) {
  return new Promise((resolve, reject) => {
    const chunks = []
    let size = 0
    request.on('data', (chunkValue) => {
      size += chunkValue.length
      if (size > limit) {
        const error = new Error('Request body too large')
        error.statusCode = 413
        reject(error)
        request.destroy()
        return
      }
      chunks.push(chunkValue)
    })
    request.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')))
    request.on('error', reject)
  })
}
