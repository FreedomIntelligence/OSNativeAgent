import { readFileSync, realpathSync } from 'node:fs'
import { createRequire } from 'node:module'
import { describe, expect, it } from 'vitest'

// Test the actual pinned dependency loaded by DSH, not a second implementation.
const requireDsh = createRequire(realpathSync('node_modules/@deepseek-ai/dsh/package.json'))
const bundled = readFileSync(requireDsh.resolve('@deepseek-ai/dsh-llm-pi-ai'), 'utf8')
const body = bundled.match(/function classifyPiAiError\(message\) \{([\s\S]*?)\n\}/)?.[1]
if (!body) throw new Error('Pinned provider classifier changed; review patch')
const classify = new Function('message', 'isQuotaExceededError', 'QUOTA_EXCEEDED_CODE', body)

describe('pinned provider error classification', () => {
  it.each([
    ['Our servers are currently overloaded. Please try again later.', 'SERVER'],
    ['An error occurred while processing your request. You can retry your request.', 'SERVER'],
    ['Internal server error', 'SERVER'], ['HTTP 503', 'SERVER'],
    ['HTTP 400 invalid request', 'INVALID_REQUEST'], ['HTTP 401', 'AUTH'],
    ['HTTP 429 rate limit', 'RATE_LIMIT'], ['Unknown provider failure', 'PI_AI_ERROR'],
    ['Too many pending requests, please retry later (request id: development-test)', 'RATE_LIMIT'],
    ['HTTP 400: invalid pending request configuration', 'INVALID_REQUEST'],
    ['Stream interrupted (OpenAIServerError). Please retry.', 'SERVER'],
    ['InternalServerError: service unavailable', 'SERVER'],
    ['400: OpenAIServerError wrapper, invalid_request_error: unsupported reasoning_effort', 'INVALID_REQUEST'],
    ['Stream interrupted (UnknownPromptError). Please retry.', 'PI_AI_ERROR'],
    ['Provider finish_reason: content_filter', 'CONTENT_FILTER'],
    ['HTTP 400: invalid request with content_filter setting', 'INVALID_REQUEST'],
    ['Unknown content_filter setting', 'PI_AI_ERROR'],
  ])('%s -> %s', (message, expected) => {
    expect(classify(message, () => false, 'QUOTA_EXCEEDED')).toBe(expected)
  })
})
