import type { Job, ScenarioResult } from '../api/types';

/** Devuelve el resultado del simulador si el job es de escenario y termino con `result`. */
export function scenarioResult(job: Job | null): ScenarioResult | null {
  if (!job || job.state !== 'ok' || !job.result) return null;
  return job.result;
}
