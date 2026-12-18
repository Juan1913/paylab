import { useState } from 'react';
import { useClient } from '../api/context';
import type { LoadOptions, RunTarget } from '../api/types';
import { errMsg, useAsync } from '../lib/hooks';
import { formatNumber } from '../lib/format';
import { scenarioResult } from '../lib/result';
import { useJob } from '../lib/useJob';
import { Alert, Badge, Card, Field, Loading, LogView } from './ui';
import { Stat } from './Stat';

const TPM_PRESETS = [30, 60, 300, 600, 1200, 3000, 6000];
const STATE_TONE = { running: 'info', ok: 'ok', error: 'bad' } as const;
const STATE_TEXT = { running: 'En curso', ok: 'Terminado', error: 'Con error' } as const;

/**
 * Lanza escenarios contra UNA pasarela. El tráfico sale por la API de esa
 * pasarela (autenticación, firma y webhooks propios).
 */
export function Launcher({ profile }: { profile: string }) {
  const client = useClient();
  const list = useAsync(() => client.scenarios(), [client]);
  const plat = useAsync(() => client.platform(), [client]);
  const [overrideMerchant, setOverrideMerchant] = useState(false);
  const [merchant, setMerchant] = useState<RunTarget['merchant']>('1');
  const [custom, setCustom] = useState(false);
  const [tpm, setTpm] = useState(120);
  const [duration, setDuration] = useState(60);
  const [arrival, setArrival] = useState<LoadOptions['arrival']>('poisson');
  const [yaml, setYaml] = useState('');
  const [jobId, setJobId] = useState<string | null>(null);
  const [label, setLabel] = useState('');
  const [error, setError] = useState<string | null>(null);
  const { job, error: jobError } = useJob(client, jobId);
  const running = job?.state === 'running';
  const tpmOk = Number.isFinite(tpm) && tpm >= 1 && tpm <= 600000;
  const durOk = Number.isInteger(duration) && duration >= 1 && duration <= 3600;
  const loadOk = !custom || (tpmOk && durOk);
  const total = tpmOk && durOk ? Math.ceil((tpm * duration) / 60) : 0;
  const sum = scenarioResult(job);

  // Escenarios de esta pasarela y los genéricos (los de otra pasarela no se muestran).
  const otherProfiles = (plat.data?.profiles ?? []).map((p) => p.name).filter((n) => n !== profile);
  const scenarios = (list.data ?? []).filter((sc) => !otherProfiles.includes(sc.name));

  const run = async (body: { name: string } | { yaml: string }, lbl: string) => {
    setError(null);
    try {
      const load = custom ? { tpm, duration_seconds: duration, arrival } : {};
      const target: Partial<RunTarget> = { profile, ...(overrideMerchant ? { merchant } : {}) };
      const r = await client.runScenario({ ...body, ...load, ...target });
      setLabel(lbl);
      setJobId(r.job_id);
    } catch (e) {
      setError(errMsg(e));
    }
  };

  return (
    <div className="stack">
      <Card title="Carga">
        <div className="options">
          <label className="inline">
            <input type="checkbox" checked={custom} onChange={(e) => setCustom(e.target.checked)} /> Elegir transacciones por minuto
          </label>
          <label className="inline">
            <input type="checkbox" checked={overrideMerchant} onChange={(e) => setOverrideMerchant(e.target.checked)} /> Elegir comercio
          </label>
          {overrideMerchant && (
            <select aria-label="Comercio virtual" value={merchant} onChange={(e) => setMerchant(e.target.value as RunTarget['merchant'])}>
              <option value="1">Comercio 1</option>
              <option value="2">Comercio 2</option>
            </select>
          )}
        </div>
        {!custom && <p className="muted">Se usa el ritmo que trae cada escenario.</p>}
        {custom && (
          <>
            <div className="form-grid">
              <Field label="Transacciones por minuto">
                {(id) => <input id={id} type="number" min={1} max={600000} step={1} value={tpm} onChange={(e) => setTpm(Number(e.target.value))} />}
              </Field>
              <Field label="Duración (segundos)">
                {(id) => <input id={id} type="number" min={1} max={3600} step={1} value={duration} onChange={(e) => setDuration(Number(e.target.value))} />}
              </Field>
              <Field label="Llegada">
                {(id) => (
                  <select id={id} value={arrival} onChange={(e) => setArrival(e.target.value as LoadOptions['arrival'])}>
                    <option value="poisson">Ráfagas (como tráfico real)</option>
                    <option value="constant">Constante</option>
                  </select>
                )}
              </Field>
            </div>
            <div className="chips-row" role="group" aria-label="Valores rápidos">
              {TPM_PRESETS.map((v) => (
                <button key={v} type="button" aria-pressed={tpm === v} className={`btn btn-sm${tpm === v ? ' btn-on' : ''}`} onClick={() => setTpm(v)}>{formatNumber(v)}/min</button>
              ))}
            </div>
            {loadOk ? (
              <p className="muted">Se enviarán unos <strong>{formatNumber(total)}</strong> pagos en {duration} s ({(tpm / 60).toFixed(1)} por segundo).</p>
            ) : (
              <Alert tone="bad">Transacciones por minuto: 1 a 600000. Duración: entero de 1 a 3600 s.</Alert>
            )}
          </>
        )}
      </Card>

      <Card title="Escenarios" actions={<span className="muted small">Se ejecutan contra {profile}</span>}>
        <Loading error={list.error} loading={list.loading} onRetry={list.reload} />
        <ul className="scenario-grid">
          {scenarios.map((sc) => (
            <li key={sc.name} className="scn">
              <div className="scn-head"><strong>{sc.name}</strong><span className="muted small">{sc.payments} pagos</span></div>
              <p className="muted small">{sc.description}</p>
              <button type="button" className="btn btn-primary btn-sm" disabled={running || !loadOk} aria-label={`Ejecutar ${sc.name}`} onClick={() => void run({ name: sc.name }, sc.name)}>
                Ejecutar
              </button>
            </li>
          ))}
        </ul>
        <details className="advanced">
          <summary>Escenario propio (YAML)</summary>
          <Field label="Pega tu escenario">
            {(id) => <textarea id={id} rows={6} value={yaml} onChange={(e) => setYaml(e.target.value)} spellCheck={false} placeholder="name: mi-escenario" />}
          </Field>
          <div className="row">
            <button type="button" className="btn" disabled={running || !yaml.trim() || !loadOk} onClick={() => void run({ yaml }, 'YAML propio')}>Ejecutar YAML</button>
          </div>
        </details>
        {error && <Alert tone="bad">{error}</Alert>}
      </Card>

      {jobId && (
        <Card title={`Ejecución: ${label}`} actions={job && <Badge tone={STATE_TONE[job.state] ?? 'muted'}>{STATE_TEXT[job.state] ?? job.state}</Badge>}>
          {jobError && <Alert tone="bad">{jobError}</Alert>}
          {running && <p className="muted">El escenario se está ejecutando. Los pagos aparecen en la pestaña Ejecución.</p>}
          {sum && (
            <>
              <div className="stats">
                <Stat label="Completados" value={`${formatNumber(sum.completed)} / ${formatNumber(sum.requested)}`} />
                <Stat label="Aprobados" value={formatNumber(sum.by_status['APPROVED'] ?? 0)} />
                <Stat label="Latencia p95" value={`${sum.latency_ms.p95} ms`} />
                <Stat label="Webhooks recibidos" value={`${sum.webhooks.received} / ${sum.webhooks.expected}`} />
              </div>
              {sum.load?.saturated && <Alert tone="warn">El generador no pudo mantener el ritmo pedido: el sistema o el propio generador está saturado.</Alert>}
              {sum.rate_limited > 0 && <Alert tone="warn">{sum.rate_limited} peticiones recibieron 429 del limitador de tasa.</Alert>}
              {sum.webhooks.missing > 0 && <Alert tone="warn">Faltan {sum.webhooks.missing} webhooks.</Alert>}
              {sum.expectation_mismatches > 0 && <Alert tone="bad">{sum.expectation_mismatches} resultados no coinciden con lo esperado por el escenario.</Alert>}
              <details className="advanced">
                <summary>Detalle completo</summary>
                <div className="stats">
                  {Object.entries(sum.by_status).map(([k, v]) => <Stat key={k} label={k} value={formatNumber(v)} />)}
                  <Stat label="Errores" value={formatNumber(sum.errors)} />
                  <Stat label="Rate limited" value={formatNumber(sum.rate_limited)} />
                  <Stat label="Latencia p50" value={`${sum.latency_ms.p50} ms`} />
                  <Stat label="Latencia máx." value={`${sum.latency_ms.max} ms`} />
                  <Stat label="3DS vistos / esperados" value={`${sum.three_ds.seen} / ${sum.three_ds.expected}`} />
                  <Stat label="Webhooks faltantes" value={formatNumber(sum.webhooks.missing)} />
                  <Stat label="Expectativas no cumplidas" value={formatNumber(sum.expectation_mismatches)} />
                  <Stat label="Duración" value={`${(sum.duration_ms / 1000).toFixed(1)} s`} />
                  <Stat label="Pagos por segundo" value={sum.payments_per_sec.toFixed(1)} />
                </div>
                {sum.load && sum.load.target_tpm > 0 && (
                  <div className="stats" aria-label="Carga lograda">
                    <Stat label="Pedidas por minuto" value={formatNumber(Math.round(sum.load.target_tpm))} />
                    <Stat label="Logradas por minuto" value={formatNumber(Math.round(sum.load.achieved_tpm))} />
                    <Stat label="Retraso máx. de programación" value={`${sum.load.max_schedule_lag_ms} ms`} />
                    <Stat label="Llegada" value={sum.load.arrival === 'poisson' ? 'Ráfagas' : 'Constante'} />
                  </div>
                )}
              </details>
            </>
          )}
          {job?.state === 'ok' && !sum && <Alert tone="warn">El escenario terminó sin resumen del simulador.</Alert>}
          <details className="advanced">
            <summary>Registro del escenario</summary>
            <LogView lines={job?.log_tail ?? []} label="Progreso del escenario" />
          </details>
        </Card>
      )}
    </div>
  );
}
