import { useCallback, useEffect, useRef, useState } from 'react';
import { ApiError } from '../api/client';

export interface Async<T> {
  data: T | null;
  error: string | null;
  loading: boolean;
  reload: () => void;
}

export function errMsg(e: unknown): string {
  if (e instanceof ApiError) return e.message;
  return e instanceof Error ? e.message : 'Error desconocido';
}

/** Carga datos y opcionalmente los refresca cada `intervalMs`. */
export function useAsync<T>(fn: () => Promise<T>, deps: unknown[], intervalMs = 0): Async<T> {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [tick, setTick] = useState(0);
  const fnRef = useRef(fn);
  useEffect(() => { fnRef.current = fn; });

  useEffect(() => {
    let alive = true;
    const run = () => {
      fnRef.current().then(
        (d) => { if (alive) { setData(d); setError(null); setLoading(false); } },
        (e: unknown) => { if (alive) { setError(errMsg(e)); setLoading(false); } },
      );
    };
    run();
    const id = intervalMs > 0 ? window.setInterval(run, intervalMs) : 0;
    return () => { alive = false; if (id) window.clearInterval(id); };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [...deps, intervalMs, tick]);

  const reload = useCallback(() => setTick((t) => t + 1), []);
  return { data, error, loading, reload };
}
