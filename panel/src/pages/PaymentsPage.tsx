import { useState } from 'react';
import { useClient } from '../api/context';
import { errMsg, useAsync } from '../lib/hooks';
import type { Limits, LoadOptions, RunTarget, PaymentStatus, WebhookStatus } from '../api/types';
import { formatDate, formatMoney, formatNumber, formatPercent } from '../lib/format';
import { scenarioResult } from '../lib/result';
import { useJob } from '../lib/useJob';
import { Alert, BarChart, Badge, Card, Field, Loading, LogView, type Tone } from '../components/ui';

const PAYMENT_STATUSES: PaymentStatus[] = ['CREATED', 'PENDING_AUTH', 'THREEDS_REQUIRED', 'APPROVED', 'DECLINED', 'EXPIRED', 'CANCELLED', 'ERROR'];
const PAY_TONE: Record<PaymentStatus, Tone> = { CREATED: 'muted', PENDING_AUTH: 'info', THREEDS_REQUIRED: 'info', APPROVED: 'ok', DECLINED: 'bad', EXPIRED: 'warn', CANCELLED: 'muted', ERROR: 'bad' };
const WH_TONE: Record<WebhookStatus, Tone> = { PENDING: 'info', DELIVERED: 'ok', FAILED: 'bad', SKIPPED: 'muted' };

function Stat({ label, value }: { label: string; value: string }) {
  return (
    <div className="stat">
      <div className="stat-value">{value}</div>
      <div className="stat-label">{label}</div>
    </div>
  );
}

function StatsCards() {
  const client = useClient();
  const [auto, setAuto] = useState(false);
  const stats = useAsync(() => client.stats(), [client], auto ? 5000 : 0);
  const s = stats.data;
  return (
    <Card
      title="Resumen de pagos"
      actions={
        <>
          <label className="inline"><input type="checkbox" checked={auto} onChange={(e) => setAuto(e.target.checked)} /> Auto-refresco (5 s)</label>
          <button type="button" className="btn btn-sm" onClick={stats.reload}>Actualizar</button>
        </>
      }
    >
      <Loading error={stats.error} loading={stats.loading && !s} onRetry={stats.reload} />
      {s && (
        <>
          <div className="stats">
            <Stat label="Tasa de aprobacion" value={s.approval_rate == null ? 'Sin datos' : formatPercent(s.approval_rate)} />
            <Stat label="Bloqueos de fraude" value={formatNumber(s.fraud_blocks)} />
            <Stat label="Webhooks entregados" value={formatNumber(s.webhooks.delivered)} />
            <Stat label="Webhooks pendientes" value={formatNumber(s.webhooks.pending)} />
            <Stat label="Webhooks fallidos" value={formatNumber(s.webhooks.failed)} />
          </div>
          <div className="grid2">
            <div>
              <h3>Sesiones por estado</h3>
              <BarChart label="Sesiones por estado" data={Object.entries(s.sessions_by_status).map(([label, value]) => ({ label, value }))} />
            </div>
            <div>
              <h3>Volumen por moneda</h3>
              <ul className="plain">
                {Object.entries(s.volume_by_currency).map(([cur, v]) => <li key={cur}><strong>{cur}</strong> {formatMoney(v, cur)}</li>)}
              </ul>
            </div>
          </div>
        </>
      )}
    </Card>
  );
}

function RateLimits({ tpm }: { tpm: number }) {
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
    <div className="stack" role="group" aria-label="Limite de tasa del nucleo">
      <h3>Limite de tasa del nucleo</h3>
      <p className="muted">Peticiones de API por minuto y comercio. Es un control real: por encima responde 429. Subelo para medir mas carga y bajalo para practicar el limite. Se pierde al reiniciar el nucleo.</p>
      <Loading error={lim.error} loading={lim.loading && !cur} onRetry={lim.reload} />
      {cur && (
        <div className="row">
          <Field label="Por minuto y comercio">
            {(id) => <input id={id} type="number" min={1} max={1000000} step={1} value={shown} onChange={(e) => setValue(Number(e.target.value))} />}
          </Field>
          <button type="button" className="btn btn-primary btn-sm" disabled={!ok || shown === cur.api_per_min} onClick={() => void apply(() => client.setLimits({ api_per_min: shown }), 'Limite aplicado: {n} por minuto.')}>Aplicar</button>
          {tpm > cur.api_per_min && (
            <button type="button" className="btn btn-sm" onClick={() => void apply(() => client.setLimits({ api_per_min: Math.ceil(tpm * 1.2) }), 'Limite aplicado: {n} por minuto.')}>Ajustar a la carga elegida ({formatNumber(Math.ceil(tpm * 1.2))})</button>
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

const TPM_PRESETS = [30, 60, 300, 600, 1200, 3000, 6000];
const STATE_TONE = { running: 'info', ok: 'ok', error: 'bad' } as const;
const STATE_TEXT = { running: 'En curso', ok: 'Terminado', error: 'Con error' } as const;

function Launcher() {
  const client = useClient();
  const list = useAsync(() => client.scenarios(), [client]);
  const plat = useAsync(() => client.platform(), [client]);
  const [profile, setProfile] = useState('');
  const [merchant, setMerchant] = useState<RunTarget['merchant']>('1');
  const [overrideMerchant, setOverrideMerchant] = useState(false);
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

  const run = async (body: { name: string } | { yaml: string }, lbl: string) => {
    setError(null);
    try {
      const load = custom ? { tpm, duration_seconds: duration, arrival } : {};
      const target: Partial<RunTarget> = { ...(profile ? { profile } : {}), ...(overrideMerchant ? { merchant } : {}) };
      const r = await client.runScenario({ ...body, ...load, ...target });
      setLabel(lbl);
      setJobId(r.job_id);
    } catch (e) {
      setError(errMsg(e));
    }
  };

  const profiles = plat.data?.profiles ?? [];
  return (
    <div className="stack">
      <div className="flow">
        <Card title="1. Qué probar">
          <Field label="Proveedor">
            {(id) => (
              <select id={id} value={profile} onChange={(e) => setProfile(e.target.value)}>
                <option value="">Según el escenario</option>
                {profiles.map((p) => <option key={p.name} value={p.name}>{p.name}{p.status !== 'ready' ? ` (${p.status})` : ''}</option>)}
              </select>
            )}
          </Field>
          <label className="inline">
            <input type="checkbox" checked={overrideMerchant} onChange={(e) => setOverrideMerchant(e.target.checked)} /> Elegir comercio
          </label>
          {overrideMerchant && (
            <select aria-label="Comercio virtual" value={merchant} onChange={(e) => setMerchant(e.target.value as RunTarget['merchant'])}>
              <option value="1">Comercio 1</option>
              <option value="2">Comercio 2</option>
            </select>
          )}
          <p className="muted small">Cada proveedor usa su propia API, firma y webhooks.</p>
        </Card>

        <Card title="2. Cuánto tráfico">
          <label className="inline">
            <input type="checkbox" checked={custom} onChange={(e) => setCustom(e.target.checked)} /> Elegir transacciones por minuto
          </label>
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
      </div>

      <Card title="3. Elige un escenario" actions={<span className="muted small">{overrideMerchant ? `Comercio ${merchant}` : 'Comercio del escenario'}</span>}>
        <Loading error={list.error} loading={list.loading} onRetry={list.reload} />
        <ul className="scenario-grid">
          {(list.data ?? []).map((sc) => (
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
        <Card title={`Resultado: ${label}`} actions={job && <Badge tone={STATE_TONE[job.state] ?? 'muted'}>{STATE_TEXT[job.state] ?? job.state}</Badge>}>
          {jobError && <Alert tone="bad">{jobError}</Alert>}
          {running && <p className="muted">El escenario se está ejecutando…</p>}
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

      <details className="advanced">
        <summary>Ajustes avanzados</summary>
        <div className="stack">
          <RateLimits tpm={tpm} />
        </div>
      </details>
    </div>
  );
}

/** ID corto (ultimos 8 caracteres) con el completo en title. */
function Id({ v }: { v: string }) {
  return <code title={v}>{v.length > 12 ? `...${v.slice(-8)}` : v}</code>;
}

function Table({ caption, head, children }: { caption: string; head: string[]; children: React.ReactNode }) {
  return (
    <div className="table-wrap tall" role="region" aria-label={caption} tabIndex={0}>
      <table>
        <caption className="sr-only">{caption}</caption>
        <thead><tr>{head.map((h) => <th key={h} scope="col">{h}</th>)}</tr></thead>
        <tbody>{children}</tbody>
      </table>
    </div>
  );
}

type Tab = 'payments' | 'webhooks' | 'fraud';
const TAB_LABEL: Record<Tab, string> = { payments: 'Pagos', webhooks: 'Webhooks', fraud: 'Bloqueos de fraude' };

function Tables() {
  const client = useClient();
  const [tab, setTab] = useState<Tab>('payments');
  const [status, setStatus] = useState('');
  const payments = useAsync(() => (tab === 'payments' ? client.payments(50, status || undefined) : Promise.resolve([])), [client, tab, status]);
  const webhooks = useAsync(() => (tab === 'webhooks' ? client.webhooks(50) : Promise.resolve([])), [client, tab]);
  const fraud = useAsync(() => (tab === 'fraud' ? client.fraud(50) : Promise.resolve([])), [client, tab]);
  const cur = tab === 'payments' ? payments : tab === 'webhooks' ? webhooks : fraud;
  const rows = cur.data ?? [];
  const empty = !cur.loading && !cur.error && rows.length === 0;
  return (
    <Card title="Datos del core (solo lectura, enmascarados)" actions={<button type="button" className="btn btn-sm" onClick={cur.reload}>Actualizar</button>}>
      <div role="tablist" aria-label="Tablas" className="tabs">
        {(Object.keys(TAB_LABEL) as Tab[]).map((t) => (
          <button key={t} type="button" role="tab" aria-selected={tab === t} className={`tab${tab === t ? ' active' : ''}`} onClick={() => setTab(t)}>{TAB_LABEL[t]}</button>
        ))}
      </div>
      {tab === 'payments' && (
        <div className="form-grid">
          <Field label="Filtrar por estado">
            {(id) => (
              <select id={id} value={status} onChange={(e) => setStatus(e.target.value)}>
                <option value="">Todos</option>
                {PAYMENT_STATUSES.map((s) => <option key={s} value={s}>{s}</option>)}
              </select>
            )}
          </Field>
        </div>
      )}
      <Loading error={cur.error} loading={cur.loading} onRetry={cur.reload} />
      {empty && <p className="muted">Sin datos.</p>}
      {!cur.loading && !cur.error && tab === 'payments' && payments.data && payments.data.length > 0 && (
        <Table caption="Pagos" head={['Fecha', 'ID', 'Comercio', 'Perfil', 'Referencia', 'Importe', 'Estado', 'Tarjeta', '3DS', 'Codigo']}>
          {payments.data.map((p) => (
            <tr key={p.id}>
              <td>{formatDate(p.created_at)}</td><td><Id v={p.id} /></td><td>{p.merchant}</td><td>{p.profile}</td><td>{p.reference}</td>
              <td className="num">{formatMoney(p.amount, p.currency)}</td>
              <td><Badge tone={PAY_TONE[p.status] ?? 'muted'}>{p.status}</Badge></td>
              <td>{p.brand ? `${p.brand} ${p.bin}...${p.last4}` : '-'}</td><td>{p.three_ds}</td><td>{p.response_code}</td>
            </tr>
          ))}
        </Table>
      )}
      {!cur.loading && !cur.error && tab === 'webhooks' && webhooks.data && webhooks.data.length > 0 && (
        <Table caption="Webhooks" head={['Fecha', 'ID', 'Tipo', 'Sesion', 'Perfil', 'Estado', 'Intentos', 'HTTP']}>
          {webhooks.data.map((w) => (
            <tr key={w.id}>
              <td>{formatDate(w.created_at)}</td><td><Id v={w.id} /></td><td>{w.type}</td><td><Id v={w.session_id} /></td><td>{w.profile}</td>
              <td><Badge tone={WH_TONE[w.status] ?? 'muted'}>{w.status}</Badge></td><td>{w.attempts}</td><td>{w.last_http || '-'}</td>
            </tr>
          ))}
        </Table>
      )}
      {!cur.loading && !cur.error && tab === 'fraud' && fraud.data && fraud.data.length > 0 && (
        <Table caption="Bloqueos de fraude" head={['Fecha', 'ID', 'Sesion', 'IP origen', 'Regla', 'Accion']}>
          {fraud.data.map((f) => (
            <tr key={f.id}>
              <td>{formatDate(f.created_at)}</td><td>{f.id}</td><td><Id v={f.session_id} /></td><td>{f.src_ip}</td><td>{f.rule}</td><td>{f.action}</td>
            </tr>
          ))}
        </Table>
      )}
    </Card>
  );
}

export default function PaymentsPage() {
  return (
    <div className="stack">
      <div className="page-head">
        <div>
          <h1>Probar pagos</h1>
          <p className="muted">Elige qué proveedor probar, cuánto tráfico enviar y ejecuta un escenario. Los resultados aparecen debajo.</p>
        </div>
      </div>
      <Launcher />
      <h2 className="section-title">Actividad del laboratorio</h2>
      <StatsCards />
      <Tables />
    </div>
  );
}
