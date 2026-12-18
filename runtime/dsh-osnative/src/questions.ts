import { createHash } from 'node:crypto'
import { Context } from '@deepseek-ai/cordis'
import {
  type AskUserQuestionAnswer,
  type AskUserQuestionItem,
  type AskUserQuestionRequest,
  UserQuestionError,
} from '@deepseek-ai/dsh-user-questions'
import z from '@deepseek-ai/schemastery'
import { sessionEvents } from './harness.js'
import { canonicalJson, type JsonObject, type JsonValue } from './wire.js'
import './link.js'
import { registerPromptSection } from './prompt-sections.js'
import './sessions.js'

export interface QuestionsConfig {
  readonly timeoutMs?: number
}

export const QuestionsConfig: z<QuestionsConfig> = z.object({
  timeoutMs: z.number().step(1).min(10_000).max(24 * 60 * 60_000).default(30 * 60_000),
})

/** Connect DeepSeekHarness's native ask-user seam to the trusted Android UI. */
export class AndroidQuestions {
  constructor(private readonly ctx: Context, private readonly config: QuestionsConfig) {
    ctx.userQuestions.registerProvider({ ask: request => this.ask(request) })
    registerPromptSection(ctx, 'osnative:user')
  }

  private async ask(request: AskUserQuestionRequest): Promise<AskUserQuestionAnswer> {
    const agent = request.agent
    if (!this.ctx.osSessions.owns(agent)) {
      throw new UserQuestionError('ask_user_question requires a live Android-owned Session', 'NO_ANDROID_SESSION')
    }
    const callId = currentAskCallId(agent)
    const questions = request.questions.map(toWireQuestion)
    const payloadDigest = createHash('sha256')
      .update(canonicalJson({ questions } as JsonObject))
      .digest('hex')
    const questionId = `ask_${createHash('sha256')
      .update(`${String(agent.id)}\u0000${callId}\u0000${payloadDigest}`)
      .digest('hex').slice(0, 32)}`
    const timeoutMs = this.config.timeoutMs ?? 30 * 60_000
    let response
    try {
      response = await this.ctx.osAndroid.request('ask_user', {
        question_id: questionId,
        session_id: String(agent.id),
        call_id: callId,
        questions,
        payload_digest: payloadDigest,
        expires_at: new Date(Date.now() + timeoutMs).toISOString(),
      }, ['user.answer', 'user.cancelled'], {
        ...(request.signal === undefined ? {} : { signal: request.signal }),
        timeoutMs,
      })
    } catch (error: unknown) {
      if (request.signal?.aborted) {
        throw new UserQuestionError('ask_user_question was cancelled', 'ASK_ABORTED')
      }
      throw new UserQuestionError(error instanceof Error ? error.message : String(error), 'ASK_UNAVAILABLE')
    }
    if (response.type === 'user.cancelled') {
      throw new UserQuestionError('the user cancelled or did not answer the question', 'ASK_CANCELLED')
    }
    return validateAnswers(response.body, request.questions, questionId, payloadDigest)
  }
}

function currentAskCallId(agent: NonNullable<AskUserQuestionRequest['agent']>): string {
  const events = sessionEvents(agent.session)
  for (let index = events.length - 1; index >= 0; index -= 1) {
    const event = events[index]!
    if (event.type === 'tool/call' && event.data.name === 'ask_user_question') {
      return String(event.data.callId)
    }
  }
  throw new UserQuestionError('no live ask_user_question call exists', 'NO_TOOL_CALL')
}

function toWireQuestion(question: AskUserQuestionItem): JsonObject {
  return {
    id: question.id,
    question: question.question,
    ...(question.detail === undefined ? {} : { detail: question.detail }),
    ...(question.header === undefined ? {} : { header: question.header }),
    ...(question.options === undefined ? {} : {
      options: question.options.map(option => ({
        label: option.label,
        ...(option.description === undefined ? {} : { description: option.description }),
      })),
    }),
    multi_select: question.multiSelect ?? false,
  }
}

function validateAnswers(
  body: JsonObject,
  questions: readonly AskUserQuestionItem[],
  expectedQuestionId: string,
  expectedDigest: string,
): AskUserQuestionAnswer {
  if (body.question_id !== expectedQuestionId || body.payload_digest !== expectedDigest) {
    throw new UserQuestionError('answer does not match the pending question', 'STALE_ANSWER')
  }
  if (!Array.isArray(body.answers)) throw new UserQuestionError('answer list is malformed', 'BAD_ANSWER')
  const byId = new Map(questions.map(question => [question.id, question]))
  if (body.answers.length !== byId.size) {
    throw new UserQuestionError('each question must be answered exactly once', 'BAD_ANSWER')
  }
  const seen = new Set<string>()
  const answers = body.answers.map(value => {
    if (!isObject(value)) throw new UserQuestionError('answer item is malformed', 'BAD_ANSWER')
    const id = requireString(value, 'id')
    const question = byId.get(id)
    if (question === undefined || seen.has(id)) throw new UserQuestionError('answer id is unknown or repeated', 'BAD_ANSWER')
    seen.add(id)
    const selected = value.selected
    if (!Array.isArray(selected) || !selected.every(item => typeof item === 'string')) {
      throw new UserQuestionError('selected answers are malformed', 'BAD_ANSWER')
    }
    if (question.multiSelect !== true && selected.length > 1) {
      throw new UserQuestionError('single-select question received multiple choices', 'BAD_ANSWER')
    }
    const allowed = new Set((question.options ?? []).map(option => option.label))
    if (selected.some(item => !allowed.has(item))) {
      throw new UserQuestionError('answer selected a choice that was not offered', 'BAD_ANSWER')
    }
    const custom = typeof value.custom === 'string' ? value.custom : undefined
    if (selected.length === 0 && (custom === undefined || custom.length === 0)) {
      throw new UserQuestionError('answer is empty', 'BAD_ANSWER')
    }
    return { id, selected, ...(custom === undefined ? {} : { custom }) }
  })
  return { answers }
}

function requireString(object: JsonObject, field: string): string {
  const value = object[field]
  if (typeof value !== 'string' || value.length === 0) throw new UserQuestionError(`${field} is missing`, 'BAD_ANSWER')
  return value
}

function isObject(value: JsonValue | undefined): value is JsonObject {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}
