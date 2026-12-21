import { createUserMessage } from '@deepseek-ai/dsh-llm'
import type { SessionEvent, UserMessage } from '@deepseek-ai/dsh-session'

declare module '@deepseek-ai/dsh-llm' {
  interface MessageSourceMap {
    androidMonitorRecovery: {
      readonly kind: 'android_monitor_recovery'
      readonly trust: 'runtime_policy'
    }
  }
}

/** One correction opportunity for observed failures; no inference from prose. */
export function needsMonitorRecovery(events: readonly SessionEvent[], turn: number): boolean {
  const start = events.findLastIndex(event => event.type === 'turn/start' && event.data.turn === turn)
  if (start < 0) return false
  const current = events.slice(start)
  const outcomes = new Map<string, boolean>()
  for (const event of current) {
    if (event.type === 'user/message' && (
      event.data.source.kind === 'android_monitor_recovery'
      || event.data.source.kind === 'android_event_delivery_guard'
    )) return false
    if (event.type === 'agent/inbox/spliced' && event.data.inserted.some(message =>
      message.source.kind === 'android_monitor_recovery'
      || message.source.kind === 'android_event_delivery_guard',
    )) return false
    if (event.type === 'tool/call' && isMonitorMutation(event.data.name, event.data.arguments)) {
      outcomes.set(event.data.callId, false)
    }
    if (event.type !== 'tool/result') continue
    for (const block of event.data.message.content) {
      if (block.type !== 'tool-result' || !outcomes.has(block.toolCallId)) continue
      const successful = block.isError !== true && event.data.error === undefined
        && block.content.some(content => {
          if (content.type !== 'text') return false
          try {
            const value: unknown = JSON.parse(content.text)
            return isRecord(value) && value.status === 'success'
          } catch { return false }
        })
      outcomes.set(block.toolCallId, successful)
    }
  }
  const finalAssistant = current.findLast(event => event.type === 'assistant/message')
  if (finalAssistant?.type === 'assistant/message' && finalAssistant.data.interrupted === true) return false
  return [...outcomes.values()].some(successful => !successful)
}

export function monitorRecoveryMessage(): UserMessage {
  return createUserMessage({
    content: [{
      type: 'text',
      text: [
        'One runtime check before this turn ends: a monitor registration or removal in this turn failed or has no confirmed successful result.',
        'Load event-monitoring if needed. Reconcile the failed operation against the current Session monitors before claiming that a watch was armed, changed or stopped.',
        'If already corrected, do not repeat it. If the outcome is unknown, inspect os_monitor_list before retrying. Correct an explicit rejection only while the responsibility remains authorized; otherwise report the remaining limitation when user delivery is required.',
        'This check does not identify missing semantic dependencies, create a new responsibility, require periodic polling, or authorize repeating App actions. It runs at most once in this turn.',
      ].join('\n'),
    }],
    source: { kind: 'android_monitor_recovery', trust: 'runtime_policy' },
  })
}

function isMonitorMutation(name: string, args: unknown): boolean {
  if (name === 'os_monitor_register' || name === 'os_monitor_remove') return true
  if (typeof args === 'string') {
    try { args = JSON.parse(args) } catch { return false }
  }
  return name === 'os_call' && isRecord(args)
    && (args.capability_id === 'os.monitor.register' || args.capability_id === 'os.monitor.remove')
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}
