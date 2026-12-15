import { useState } from 'react';
import { useClient } from '../api/context';
import type { Limits } from '../api/types';
import { errMsg, useAsync } from '../lib/hooks';
import { formatNumber } from '../lib/format';
import { Alert, Field, Loading } from './ui';

/** Límite de peticiones por minuto y comercio del núcleo (control real: responde 429). */
export function RateLimits({ tpm = 0 }: { tpm?: number }) {
  const client = useClient();
  const lim = useAsync(() => client.limits(), [client]);
  const [value, setValue] = useState<number | null>(null);
  const [msg, setMsg] = useState<{ tone: 'ok' | 'bad'; text: string } | null>(null);
  const cur: Limits | null = lim.data ?? null;
  const shown = value ?? cur?.api_per_min ?? 0;
  const ok = Number.isInteger(shown) && shown >= 1 && shown <= 1000000;
  const apply = async (fn: () => Promise<Limits>, text: string) => {
    setMsg(null);
    try {
      const l = await fn();
      setValue(null);
      setMsg({ tone: 'ok', text: text.replace('{n}', formatNumber(l.api_per_min)) });
      lim.reload();
    } catch (e) {
      setMsg({ tone: 'bad', text: errMsg(e) });
    }
  };
  return (
    <div className="stack" role="group" aria-label="Límite de tasa del núcleo">
      <p className="muted">Peticiones de API por minuto y comercio. Es un control real: por encima responde 429. Se pierde al reiniciar el núcleo.</p>
      <Loading error={lim.error} loading={lim.loading && !cur} onRetry={lim.reload} />
      {cur && (
        <div className="row">
          <Field label="Por minuto y comercio">
            {(id) => <input id={id} type="number" min={1} max={1000000} step={1} value={shown} onChange={(e) => setValue(Number(e.target.value))} />}
          </Field>
          <button type="button" className="btn btn-primary btn-sm" disabled={!ok || shown === cur.api_per_min} onClick={() => void apply(() => client.setLimits({ api_per_min: shown }), 'Límite aplicado: {n} por minuto.')}>Aplicar</button>
          {tpm > cur.api_per_min && (
            <button type="button" className="btn btn-sm" onClick={() => void apply(() => client.setLimits({ api_per_min: Math.ceil(tpm * 1.2) }), 'Límite aplicado: {n} por minuto.')}>Ajustar a la carga elegida ({formatNumber(Math.ceil(tpm * 1.2))})</button>
          )}
          <button type="button" className="btn btn-sm" disabled={!cur.overridden} onClick={() => void apply(() => client.resetLimits(), 'Restablecido al valor del entorno: {n} por minuto.')}>Restablecer ({formatNumber(cur.api_per_min_default)})</button>
        </div>
      )}
      {cur && <p className="muted">Actual: {formatNumber(cur.api_per_min)} por minuto{cur.overridden ? ' (ajustado)' : ' (valor del entorno)'}.</p>}
      {!ok && <Alert tone="bad">Entre 1 y 1.000.000 por minuto.</Alert>}
      {msg && <Alert tone={msg.tone}>{msg.text}</Alert>}
    </div>
  );
}
