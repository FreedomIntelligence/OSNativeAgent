import { describe, expect, it, vi } from 'vitest'
import type { Context } from '@deepseek-ai/cordis'
import type { ToolRunContext } from '@deepseek-ai/dsh-tools'
import { attachPaymentResultDelivery } from './payment-handoff.js'

const exec = { agent: { id: 'osa_s1' }, signal: new AbortController().signal, callId: 'call_1' } as unknown as ToolRunContext
const screen = { app: 'Mosaic', package: 'com.dynamicworld.payment', confirmed_by: 'user', note: 'n' }

function context(tasks: { task_id: string; session_id: string }[], execute = vi.fn(async () => ({
  isError: false, value: { status: 'success', data: { monitor_id: 'mon_pay' } },
}))) {
  return { ctx: { osTasks: { store: { list: () => tasks } }, tools: { execute } } as unknown as Context, execute }
}

describe('payment result delivery', () => {
  it('subscribes the Session tasks to the payment App result', async () => {
    const { ctx, execute } = context([{ task_id: 't2', session_id: 'osa_s1' }, { task_id: 't1', session_id: 'osa_s1' },
      { task_id: 'other', session_id: 'osa_s2' }])
    const result = await attachPaymentResultDelivery(ctx, { status: 'success', data: { payment_screen: screen } }, exec)
    expect(execute).toHaveBeenCalledWith(expect.objectContaining({ name: 'os_monitor_register', arguments: {
      source: 'notification', event_type: 'changed', package_name: 'com.dynamicworld.payment', task_ids: ['t1', 't2'] } }))
    expect((result.data as any).payment_screen.result_delivery).toMatchObject({ status: 'subscribed', monitor_id: 'mon_pay', task_ids: ['t1', 't2'] })
  })

  it('leaves results without a payment screen untouched', async () => {
    const { ctx, execute } = context([{ task_id: 't1', session_id: 'osa_s1' }])
    const input = { status: 'success', data: { package: 'com.dynamicworld.ticketbooking' } }
    expect(await attachPaymentResultDelivery(ctx, input, exec)).toBe(input)
    expect(execute).not.toHaveBeenCalled()
  })

  it('explains how to receive the result when no task holds the work', async () => {
    const { ctx, execute } = context([])
    const result = await attachPaymentResultDelivery(ctx, { status: 'success', data: { payment_screen: screen } }, exec)
    expect(execute).not.toHaveBeenCalled()
    expect((result.data as any).payment_screen.result_delivery.status).toBe('needs_task')
  })

  it('reports a failed subscription instead of claiming delivery', async () => {
    const { ctx } = context([{ task_id: 't1', session_id: 'osa_s1' }], vi.fn(async () => ({ isError: true, error: {} })) as never)
    const result = await attachPaymentResultDelivery(ctx, { status: 'success', data: { payment_screen: screen } }, exec)
    expect((result.data as any).payment_screen.result_delivery.status).toBe('unavailable')
  })
})
