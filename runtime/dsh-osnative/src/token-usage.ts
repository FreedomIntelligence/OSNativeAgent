/** DSH cache buckets are optional. Default only absent optional buckets;
 * missing required usage is still unknown, including failed-stream usage. */
export function normalizeTokenUsage(raw: unknown): Record<string, unknown> | undefined {
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) return undefined
  const usage = { ...raw } as Record<string, unknown>
  if (['inputTokens', 'outputTokens'].every(key => Number.isSafeInteger(usage[key]) && Number(usage[key]) >= 0)) {
    for (const key of ['cacheReadTokens', 'cacheWriteTokens']) {
      if (usage[key] === undefined || usage[key] === null) usage[key] = 0
    }
  }
  return usage
}
