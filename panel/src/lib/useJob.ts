import { useEffect, useState } from 'react';
import type { Client } from '../api/client';
import type { Job } from '../api/types';
import { errMsg } from './hooks';

export const JOB_POLL_MS = 2000;

/** Sigue un job cada 2 s hasta que deja de estar en `running`. */
export function useJob(client: Client, jobId: string | null, onDone?: (j: Job) => void) {
  const [job, setJob] = useState<Job | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!jobId) return;
    let alive = true;
    let timer = 0;
    const poll = async () => {
      try {
        const j = await client.job(jobId);
        if (!alive) return;
        setJob(j);
        setError(null);
        if (j.state === 'running') timer = window.setTimeout(() => void poll(), JOB_POLL_MS);
        else onDone?.(j);
      } catch (e) {
        if (!alive) return;
        setError(errMsg(e));
        timer = window.setTimeout(() => void poll(), JOB_POLL_MS);
      }
    };
    void poll();
    return () => { alive = false; window.clearTimeout(timer); };
    // onDone se lee solo al terminar; no debe reiniciar el sondeo.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [client, jobId]);

  return { job: jobId ? job : null, error };
}
