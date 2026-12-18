import { afterEach, describe, expect, it, vi } from 'vitest'
import { Context } from '@deepseek-ai/cordis'
import { surfaceAllows } from './appfunction-surface.js'
import {
  eventSourceCapabilityAllowed, eventSources, eventSourcesMetadata, installEventSourcesAblation,
  monitorSourceError, NO_EVENT_SOURCES_GUIDANCE, SUBSCRIPTION_ONLY_APPFUNCTIONS,
} from './event-sources.js'
import { worldJournalEnabled } from './tasks.js'

describe('event-sources ablation', () => {
  afterEach(() => vi.unstubAllEnvs())

  it('is all by default and changes nothing', () => {
    expect(eventSources({})).toBe('all')
    expect(() => eventSources({ OSA_EVENT_SOURCES: 'timer' })).toThrow('OSA_EVENT_SOURCES')
    expect(monitorSourceError({ source: 'notification' }, 'all')).toBeUndefined()
    expect(eventSourceCapabilityAllowed('com.dynamicworld.ticketbooking/subscribeFlight', 'all')).toBe(true)
    expect(worldJournalEnabled({})).toBe(true)
    expect(eventSourcesMetadata()).toEqual({ mode: 'all' })
  })

  it('time accepts only time monitors and refuses the others with guidance', () => {
    expect(monitorSourceError({ source: 'time', event_type: 'deadline_reached' }, 'time')).toBeUndefined()
    for (const source of ['notification', 'app_event', 'battery', 'network', 'location', 'screen'])
      expect(monitorSourceError({ source }, 'time')).toMatchObject({ status: 'denied', error: { code: 'EVENT_SOURCE_UNAVAILABLE' } })
  })

  it('time blocks follow/alert functions but keeps the offer lookup, and turns the journal off', () => {
    vi.stubEnv('OSA_EVENT_SOURCES', 'time')
    expect(SUBSCRIPTION_ONLY_APPFUNCTIONS.size).toBe(15)
    expect(surfaceAllows('com.dynamicworld.ticketbooking/subscribeFlight', 'all')).toBe(false)
    expect(surfaceAllows('com.dynamicworld.shopping/subscribePriceAlert', 'all')).toBe(false)
    expect(surfaceAllows('com.dynamicworld.ticketbooking/searchAlertOffers', 'all')).toBe(true)
    expect(surfaceAllows('com.dynamicworld.ticketbooking/bookTicket', 'all')).toBe(true)
    expect(surfaceAllows('os.monitor.register', 'all')).toBe(true)
    expect(worldJournalEnabled({ OSA_EVENT_SOURCES: 'time' })).toBe(false)
    expect(worldJournalEnabled({ OSA_EVENT_SOURCES: 'time', OSA_WORLD_JOURNAL: 'on' })).toBe(false)
    expect(eventSourcesMetadata()).toMatchObject({ mode: 'time', monitor_sources: ['time'], background_journal: false })
  })

  it('adds the guidance to owned sessions only in time mode', async () => {
    for (const mode of ['all', 'time'] as const) {
      const ctx = new Context()
      ctx.provide('osSessions', { owns: () => true })
      installEventSourcesAblation(ctx, mode)
      const assembled: any = await ctx.serial('system-prompt/assemble' as never, { contexts: [] } as never,
        { agent: {} } as never, (async () => ({ contexts: [] })) as never)
      // In `all` mode nothing is installed, so no handler assembles the prompt.
      expect(assembled?.contexts ?? []).toEqual(mode === 'time' ? [{ name: 'osnative:event-sources', text: NO_EVENT_SOURCES_GUIDANCE }] : [])
    }
  })
})
