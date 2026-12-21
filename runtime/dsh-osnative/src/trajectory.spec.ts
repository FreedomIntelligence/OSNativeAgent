import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { SessionEvent } from '@deepseek-ai/dsh-session'
import { deriveSessionMetrics, SessionMetricsAccumulator, TrajectoryRecorder } from './trajectory.js'

afterEach(() => { vi.useRealTimers(); vi.restoreAllMocks() })

describe('activation evidence export', () => {
  it('exports actual decisions in a redacted sidecar while preserving the model journal', () => {
    const root = mkdtempSync(join(tmpdir(), 'activation-export-')), id = 'osa_trajectory-rolling'
    try {
      mkdirSync(join(root, id))
      const model = '{"event_type":"turn/end"}\n'
      writeFileSync(join(root, id, 'model.jsonl'), model)
      const recorder = Object.assign(Object.create(TrajectoryRecorder.prototype), { root, flushSummaries: vi.fn() }) as TrajectoryRecorder
      const raw = { session_id: id, event_id: 'evt-1', monitor_id: 'mon-1', source: 'time' }
      recorder.activation(raw, { stage: 'suppressed', activation_mode: 'rolling', reason: 'rolling_unchanged_poll',
        public_observation: { status: 'moving', auth_token: 'private-credential' } })
      const files = recorder.snapshot(id).files as Record<string, string>
      expect(JSON.parse(files[`${id}/activation.jsonl`]!)).toMatchObject({ protocol: 'osnative.activation.v1', raw_event: raw,
        stage: 'suppressed', public_observation: { status: 'moving', auth_token: '<redacted>' } })
      expect(files[`${id}/model.jsonl`]).toBe(model)
      expect(readFileSync(join(root, id, 'model.jsonl'), 'utf8')).toBe(model)
    } finally { rmSync(root, { recursive: true, force: true }) }
  })
})

describe('incremental summary cache', () => {
  it('only aggregates appended events and rebuilds after history replacement', () => {
    vi.useFakeTimers()
    const recorder = { summaries: new Map(), pendingSummaries: new Set(), summaryTimer: undefined,
      flushSummaries: vi.fn() }
    const write = Reflect.get(TrajectoryRecorder.prototype, 'writeSummary')
    const event = (name: string, seq: number) => ({ type: 'tool/call', time: seq, seq, data: { name, turn: 1, step: seq } })
    const session = { events: [event('first', 1)] }
    write.call(recorder, 'session', session)
    const cache = recorder.summaries.get('session')
    const append = vi.spyOn(cache.metrics, 'append')
    session.events.push(event('second', 2))
    write.call(recorder, 'session', session)
    expect(append.mock.calls[0][0]).toHaveLength(1)
    expect(cache.metrics.snapshot().tool_calls_by_name).toEqual({ first: 1, second: 1 })
    session.events = [event('replacement', 1)]
    write.call(recorder, 'session', session)
    expect(recorder.summaries.get('session').metrics.snapshot().tool_calls_by_name).toEqual({ replacement: 1 })
    expect(recorder.flushSummaries).not.toHaveBeenCalled()
    vi.advanceTimersByTime(250)
    expect(recorder.flushSummaries).toHaveBeenCalledTimes(1)
  })

  it('flushes before evicting old sessions and flushes immediately at turn end', () => {
    vi.useFakeTimers()
    const recorder = { summaries: new Map(), pendingSummaries: new Set(), summaryTimer: undefined,
      flushSummaries: vi.fn() }
    const write = Reflect.get(TrajectoryRecorder.prototype, 'writeSummary')
    for (let i = 0; i < 65; i++) write.call(recorder, `session-${i}`, { events: [{ type: 'turn/start', time: i, data: {} }] })
    expect(recorder.summaries.size).toBe(64)
    expect(recorder.flushSummaries).toHaveBeenCalledWith('session-0')
    write.call(recorder, 'ending', { events: [{ type: 'turn/end', time: 66, data: { reason: { kind: 'completed' } } }] })
    expect(recorder.flushSummaries).toHaveBeenCalledWith('ending')
  })
})

describe('model retry export', () => {
  it('preserves public coordinates and prices while redacting explicit credentials', () => {
    const exported: { data: unknown }[] = []
    const recorder = {
      ctx: { osSessions: { owns: () => true }, agents: { get: () => ({}) } },
      append: (_id: string, _file: string, record: { data: unknown }) => exported.push(record),
      writeSummary: () => undefined,
    }
    const event = { type: 'assistant/message', seq: 1, time: 1,
      data: { text: '116.455123,39.937456 price 123456 验证码：654321', otp: '123456' } }
    Reflect.get(TrajectoryRecorder.prototype, 'sessionEvent').call(recorder, { id: 'osa_test' }, event)
    expect(exported[0].data).toEqual({ text: '116.455123,39.937456 price 123456 验证码：<redacted-otp>', otp: '<redacted>' })
  })
  it('exports retries without counting another response, step, or tool action', () => {
    const exported: { file: string, record: unknown }[] = []
    const recorder = {
      ctx: { osSessions: { owns: () => true }, agents: { get: () => ({}) } },
      append: (_id: string, file: string, record: unknown) => exported.push({ file, record }),
      writeSummary: () => undefined,
    }
    const events = ['llm/retry', 'llm/retry-started'].map((type, seq) => ({
      type, seq, time: 1, data: { attempt: 1, turn: 1, step: 1 },
    })) as unknown as SessionEvent[]
    for (const event of events) {
      Reflect.get(TrajectoryRecorder.prototype, 'sessionEvent').call(recorder, { id: 'osa_test' }, event)
    }
    expect(exported.map(item => item.file)).toEqual(['model.jsonl', 'model.jsonl'])
    const metrics = deriveSessionMetrics(events)
    expect(metrics.steps).toBe(0)
    expect(metrics.tool_calls).toBe(0)
    expect(metrics.token_usage.available).toBe(false)
  })
})


describe('deriveSessionMetrics', () => {
  it('excludes retained context replacements from actions, questions and model usage', () => {
    const original = [
      { type: 'tool/call', seq: 0, time: 1, data: { name: 'ask_user_question', arguments: { questions: [{}, {}, {}] } } },
      { type: 'assistant/message', seq: 1, time: 2,
        data: { usage: { inputTokens: 2, outputTokens: 3, cacheReadTokens: 0, cacheWriteTokens: 0 } } },
    ] as unknown as SessionEvent[]
    const replacements = original.map((event, index) => ({ ...event, seq: index + 2, time: 99,
      surfaceOp: { op: 'replace', start: event.seq, end: event.seq }, sourceEventSeqs: [event.seq] })) as SessionEvent[]
    const metrics = new SessionMetricsAccumulator()
    metrics.append(original)
    metrics.append(replacements)
    expect(metrics.snapshot()).toMatchObject({ tool_calls: 1, model_responses: 1,
      ask_user_count: 3, ask_user_call_count: 1, elapsed_ms: 1, token_usage: { total_tokens: 5 } })
  })
  it('updates long-session counters incrementally without exposing mutable snapshots', () => {
    const accumulator = new SessionMetricsAccumulator()
    accumulator.append([{ type: 'request/header', time: 10, data: { header: { tools: [{ name: 'app_notes_create' }] } } },
      { type: 'assistant/message', time: 20, data: { usage: { inputTokens: 2, outputTokens: 3, cacheReadTokens: 0, cacheWriteTokens: 0 } } },
    ] as unknown as SessionEvent[])
    const first = accumulator.snapshot()
    first.tool_surface.first.total = 999
    accumulator.append(Array.from({ length: 10000 }, (_, index) => ({ type: 'tool/call', time: index + 30,
      data: { name: 'app_notes_create', turn: 1, step: index + 1 } })) as unknown as SessionEvent[])
    accumulator.append([{ type: 'turn/end', time: 10030, data: { reason: { kind: 'completed' } } }] as unknown as SessionEvent[])
    const latest = accumulator.snapshot()
    expect(latest.steps).toBe(10001)
    expect(latest.tool_use_rounds).toBe(10000)
    expect(latest.tool_surface.first.total).toBe(1)
    expect(latest.token_usage.total_tokens).toBe(5)
    expect(latest.elapsed_ms).toBe(10020)
    latest.tool_calls_by_name.app_notes_create = 0
    expect(accumulator.snapshot().tool_calls_by_name.app_notes_create).toBe(10000)
  })
  it('records gateway usage and one round for parallel calls in one step', () => {
    const events = [
      { type: 'user/message', time: 1, data: { source: { kind: 'android_query' } } },
      { type: 'turn/start', time: 2, data: { turn: 1 } },
      { type: 'step/start', time: 3, data: { turn: 1, step: 1 } },
      {
        type: 'request/header',
        time: 3,
        data: { header: { tools: [{ name: 'system_battery_get' }, { name: 'app_calendar_query' }] } },
      },
      { type: 'tool/call', time: 4, data: { turn: 1, step: 1, name: 'system_battery_get' } },
      { type: 'tool/call', time: 5, data: { turn: 1, step: 1, name: 'system_network_get' } },
      {
        type: 'tool/result',
        time: 6,
        data: { message: { content: [{ text: '{"status":"success"}' }] } },
      },
      {
        type: 'assistant/message',
        time: 7,
        data: { usage: { inputTokens: 100, outputTokens: 20, cacheReadTokens: 10 } },
      },
    ] as unknown as SessionEvent[]

    const metrics = deriveSessionMetrics(events)

    expect(metrics.turns).toBe(1)
    expect(metrics.steps).toBe(2)
    expect(metrics.reasoning_steps).toBe(1)
    expect(metrics.tool_calls).toBe(2)
    expect(metrics.tool_use_rounds).toBe(1)
    expect(metrics.successful_tool_results).toBe(1)
    expect(metrics.tool_calls_by_name).toEqual({
      system_battery_get: 1,
      system_network_get: 1,
    })
    expect(metrics.tool_surface).toEqual({
      snapshot_count: 1,
      first: { total: 2, app: 1 },
      latest: { total: 2, app: 1 },
      min_total: 2,
      max_total: 2,
      min_app: 1,
      max_app: 1,
    })
    expect(metrics.token_usage).toEqual({
      available: true,
      source: 'model_gateway_usage',
      input_tokens_semantics: 'includes_cache_read_and_write',
      uncached_input_tokens: 100,
      input_tokens: 110,
      output_tokens: 20,
      cache_read_tokens: 10,
      cache_write_tokens: 0,
      total_tokens: 130,
    })
  })

  it('marks absent token usage unavailable', () => {
    const metrics = deriveSessionMetrics([])
    expect(metrics.tool_surface).toEqual({
      snapshot_count: 0,
      first: null,
      latest: null,
      min_total: null,
      max_total: null,
      min_app: null,
      max_app: null,
    })
    expect(metrics.token_usage).toEqual({
      available: false,
      source: 'unavailable',
      input_tokens_semantics: 'includes_cache_read_and_write',
      uncached_input_tokens: null,
      input_tokens: null,
      output_tokens: null,
      cache_read_tokens: null,
      cache_write_tokens: null,
      total_tokens: null,
    })
  })

  it('does not present partial model usage as a complete total', () => {
    const metrics = deriveSessionMetrics([
      { type: 'assistant/message', time: 1, data: { usage: { inputTokens: 100, outputTokens: 10 } } },
      { type: 'assistant/message', time: 2, data: {} },
      { type: 'turn/end', time: 3, data: { reason: { kind: 'completed' } } },
    ] as unknown as SessionEvent[])
    expect(metrics.token_usage.total_tokens).toBeNull()
    expect(metrics.token_usage_coverage.known_sums.inputTokens).toBe(100)
    expect(metrics.token_usage_coverage.complete).toBe(false)
    expect(metrics.steps).toBe(1)
    expect(metrics.terminal_actions).toBe(1)
  })

  it('defaults optional null cache buckets without discarding reported input', () => {
    const metrics = deriveSessionMetrics([
      { type: 'assistant/message', time: 1, data: { usage: { inputTokens: 10, outputTokens: 2, cacheReadTokens: null } } },
      { type: 'assistant/message', time: 2, data: { usage: { inputTokens: 20, outputTokens: 3, cacheReadTokens: 7 } } },
    ] as unknown as SessionEvent[])
    expect(metrics.token_usage).toMatchObject({ input_tokens: 37, output_tokens: 5,
      cache_read_tokens: 7, cache_write_tokens: 0, total_tokens: 42 })
    expect(metrics.token_usage_coverage.complete).toBe(true)
  })
})


describe('individual user question metrics', () => {
  const ask = (count: number, time: number): SessionEvent => ({ type: 'tool/call', time,
    data: { name: 'ask_user_question', arguments: { questions: Array.from({ length: count }, (_, i) =>
      ({ id: `q${i}`, question: `Question ${i}?` })) } } }) as unknown as SessionEvent

  it('counts each question once when appended, excluding results and model repair responses', () => {
    const accumulator = new SessionMetricsAccumulator()
    accumulator.append([ask(4, 1)])
    expect(accumulator.snapshot().ask_user_count).toBe(4)
    accumulator.append([{ type: 'tool/result', time: 2, data: { name: 'ask_user_question' } },
      { type: 'assistant/message', time: 3, data: {} }] as unknown as SessionEvent[])
    expect(accumulator.snapshot().ask_user_count).toBe(4)
    accumulator.append([ask(2, 4)])
    const metrics = accumulator.snapshot()
    expect(metrics.ask_user_count).toBe(6)
    expect(metrics.ask_user_call_count).toBe(2)
    expect(metrics.tool_calls_by_name).toEqual({ ask_user_question: 2 })
    expect(metrics.ask_user_count_unit).toBe('individual_question')
  })

  it('does not infer an item count from missing or invalid arguments', () => {
    const metrics = deriveSessionMetrics([ask(4, 1), { type: 'tool/call', time: 2,
      data: { name: 'ask_user_question', arguments: '{' } }] as unknown as SessionEvent[])
    expect(metrics.ask_user_count).toBeNull()
    expect(metrics.known_ask_user_count).toBe(4)
    expect(metrics.ask_user_count_complete).toBe(false)
    expect(metrics.ask_user_call_count).toBe(2)
  })
})

describe('individual user questions', () => {
  it('counts question items across batches while excluding results and repairs', () => {
    const events = [
      { type: 'tool/call', time: 1, data: { name: 'ask_user_question', arguments: { questions: [{}, {}, {}, {}] } } },
      { type: 'tool/call', time: 2, data: { name: 'ask_user_question', arguments: JSON.stringify({ questions: [{}, {}] }) } },
      { type: 'tool/result', time: 3, data: { name: 'ask_user_question' } },
      { type: 'llm/retry', time: 4, data: {} },
    ] as unknown as SessionEvent[]
    expect(deriveSessionMetrics(events)).toMatchObject({ ask_user_count: 6, ask_user_call_count: 2 })
  })
  it('reports unknown counts when a batch has no readable question arguments', () => {
    const metrics = deriveSessionMetrics([{ type: 'tool/call', time: 1,
      data: { name: 'ask_user_question' } }] as unknown as SessionEvent[])
    expect(metrics).toMatchObject({ ask_user_count: null, known_ask_user_count: 0, ask_user_call_count: 1 })
  })
})
