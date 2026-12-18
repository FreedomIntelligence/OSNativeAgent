import type { Session } from '@deepseek-ai/dsh-session'
import { sessionEvents } from './harness.js'
import './sessions.js'

/** Exact delivered owner messages, collected by the runtime, never supplied by a tool argument. */
export interface TaskInput {
  readonly session_id: string
  readonly query_id: string
  readonly source_seq: number
  readonly text: string
  readonly submitted_at_device?: string
  readonly timezone_at_submission?: string
}

export function sessionTaskInputs(session: Session): TaskInput[] {
  return sessionEvents(session).flatMap(event => {
    if (event.type !== 'user/message' || event.data.source.kind !== 'android_query') return []
    const source = event.data.source
    return [{ session_id: String(session.id), query_id: source.queryId, source_seq: event.seq,
      text: event.data.content.filter(block => block.type === 'text').map(block => block.text).join('\n'),
      ...(source.submittedAtDevice ? { submitted_at_device: source.submittedAtDevice } : {}),
      ...(source.timezoneAtSubmission ? { timezone_at_submission: source.timezoneAtSubmission } : {}) }]
  })
}

export function taskInputKey(input: TaskInput): string { return `${input.session_id}\0${input.query_id}` }

export function mergeTaskInputs(previous: readonly TaskInput[] = [], incoming: readonly TaskInput[] = []): TaskInput[] {
  const entries = new Map<string, TaskInput>()
  for (const input of [...previous, ...incoming]) {
    const key = taskInputKey(input), old = entries.get(key)
    if (old && JSON.stringify(old) !== JSON.stringify(input)) throw new Error('Original task input identity conflict')
    entries.set(key, { ...input })
  }
  return [...entries.values()]
}

export function parseTaskInputs(value: unknown): TaskInput[] {
  if (!Array.isArray(value)) throw new Error('Invalid original task inputs')
  const inputs = value.map((item: unknown): TaskInput => {
    if (!item || typeof item !== 'object') throw new Error('Invalid original task input')
    const input = item as Record<string, unknown>
    if (typeof input.session_id !== 'string' || !/^osa_[A-Za-z0-9-]{8,116}$/u.test(input.session_id)
      || typeof input.query_id !== 'string' || !input.query_id || input.query_id.length > 256
      || !Number.isSafeInteger(input.source_seq) || Number(input.source_seq) < 0
      || typeof input.text !== 'string'
      || (input.submitted_at_device !== undefined && typeof input.submitted_at_device !== 'string')
      || (input.timezone_at_submission !== undefined && typeof input.timezone_at_submission !== 'string')) {
      throw new Error('Invalid original task input provenance')
    }
    return { session_id: input.session_id, query_id: input.query_id, source_seq: Number(input.source_seq), text: input.text,
      ...(typeof input.submitted_at_device === 'string' ? { submitted_at_device: input.submitted_at_device } : {}),
      ...(typeof input.timezone_at_submission === 'string' ? { timezone_at_submission: input.timezone_at_submission } : {}) }
  })
  return mergeTaskInputs([], inputs)
}

/** Inputs already visible as original user messages need not be repeated at every wake. */
export function missingTaskInputs(session: Session, inputs: readonly TaskInput[]): TaskInput[] {
  const events = sessionEvents(session)
  const visible = new Set([...session.surface.nodes].flatMap(seq => {
    const event = events[seq]
    return event?.type === 'user/message' && event.data.source.kind === 'android_query'
      ? [`${String(session.id)}\0${event.data.source.queryId}`] : []
  }))
  return mergeTaskInputs([], inputs).filter(input => !visible.has(taskInputKey(input)))
}
