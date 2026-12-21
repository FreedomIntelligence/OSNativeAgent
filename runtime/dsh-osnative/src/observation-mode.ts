export type ObservationMode = 'text' | 'hybrid'

export function observationMode(env: NodeJS.ProcessEnv = process.env): ObservationMode {
  const legacy = env.OSA_MODEL_INPUT
  if (legacy !== undefined && legacy !== 'text' && legacy !== 'text,image') {
    throw new Error('OSA_MODEL_INPUT must be text or text,image')
  }
  const mode = env.OSA_OBSERVATION_MODE ?? (legacy === 'text' ? 'text' : 'hybrid')
  if (mode !== 'text' && mode !== 'hybrid') throw new Error('OSA_OBSERVATION_MODE must be text or hybrid')
  if (legacy !== undefined && legacy !== (mode === 'text' ? 'text' : 'text,image')) {
    throw new Error('OSA_OBSERVATION_MODE conflicts with OSA_MODEL_INPUT; remove the legacy setting')
  }
  return mode
}

export const TEXT_OBSERVATION_GUIDANCE = 'Observation mode: text. Image inputs, screenshot tools and historical image recall are unavailable. Use current UI trees and structured tool results; GUI actions return text observations. Do not infer unseen image content. If required information is only visual, report the limitation or ask the user.'
