import { useState } from 'react';
import { ApiError } from '../api/client';
import { useClient } from '../api/context';
import type { CloudCompute, CloudState, ProfileStatus, ServiceAction, ServiceInfo } from '../api/types';
import { errMsg, useAsync } from '../lib/hooks';
import { formatDate, formatMem, formatUptime } from '../lib/format';
import { useJob } from '../lib/useJob';
import { Alert, Badge, Card, ConfirmDialog, DataTable, Field, Loading, LogView, type Tone } from '../components/ui';

const ACTION_LABEL: Record<ServiceAction, string> = { start: 'Iniciar', stop: 'Detener', restart: 'Reiniciar' };
const COMPUTE: Record<'aws' | 'azure', CloudCompute[]> = { aws: ['ecs', 'eks'], azure: ['container_apps', 'aks'] };
const DEFAULT_REGION = { aws: 'us-east-1', azure: 'eastus' } as const;
const CLOUD_TONE: Record<CloudState, Tone> = { down: 'muted', starting: 'info', applying: 'info', up: 'ok', destroying: 'warn', error: 'bad' };
const PROFILE_TONE: Record<ProfileStatus, Tone> = { ready: 'ok', experimental: 'warn', planned: 'muted' };

function svcTone(s: ServiceInfo): Tone {
  if (s.state === 'running') return s.health === 'unhealthy' ? 'bad' : 'ok';
  if (s.state === 'restarting') return 'warn';
  return 'muted';
}

const FRIENDLY: Record<string, { title: string; desc: string }> = {
  db: { title: 'Base de datos', desc: 'PostgreSQL con los pagos y el libro contable.' },
  issuer: { title: 'Emisor ISO 8583', desc: 'Banco emisor simulado: saldos, límites y latencias.' },
  acquirer: { title: 'Adquirente', desc: 'Autoriza los pagos y habla ISO 8583 con el emisor.' },
  core: { title: 'Núcleo de pagos', desc: 'La pasarela: sesiones, checkout, 3DS y webhooks.' },
  edge: { title: 'Entrada (edge)', desc: 'Proxy público de la pasarela, en el puerto 8080.' },
  merchantsim: { title: 'Comercios simulados', desc: 'Genera tráfico de pago y recibe los webhooks.' },
  control: { title: 'Control', desc: 'La API que usa este panel.' },
  panelproxy: { title: 'Acceso al panel', desc: 'Sirve este panel en el puerto 8090.' },
  dockerproxy: { title: 'Docker seguro', desc: 'Filtro de acceso a Docker para el control.' },
};
// Servicios que no se detienen desde el panel (cortarían el propio panel).
const PROTECTED = new Set(['control', 'panelproxy', 'dockerproxy']);
// Opcionales: nube emulada (necesita LOCALSTACK_AUTH_TOKEN). No cuentan como pendientes ni entran en "Levantar todo".
const isOptional = (n: string) => n.startsWith('localstack');
const ORDER = ['db', 'issuer', 'acquirer', 'core', 'edge', 'merchantsim'];
const orderOf = (n: string) => { const i = ORDER.indexOf(n); return i < 0 ? 99 : i; };

function Kpi({ label, value, unit, sub }: { label: string; value: string | number; unit?: string; sub?: string }) {
  return (
    <div className="kpi">
      <div className="kpi-label">{label}</div>
      <div className="kpi-value">{value}{unit && <small> {unit}</small>}</div>
      {sub && <div className="kpi-sub">{sub}</div>}
    </div>
  );
}

function ServiceCard({ s, onAction, onLogs }: { s: ServiceInfo; onAction: (a: ServiceAction) => void; onLogs: () => void }) {
  const tone = svcTone(s);
  const up = s.state === 'running';
  const f = FRIENDLY[s.name];
  return (
    <article className={`svc${up ? '' : ' is-down'}`} aria-label={f?.title ?? s.name}>
      <div className="svc-top">
        <div className="svc-name">
          <span className={`dot dot-${tone === 'muted' ? 'off' : tone}`} aria-hidden="true" />
          {f?.title ?? s.name}
        </div>
        <Badge tone={tone}>{up ? (s.health === 'unhealthy' ? 'con fallos' : 'activo') : s.state === 'restarting' ? 'reiniciando' : isOptional(s.name) ? 'opcional' : 'detenido'}</Badge>
      </div>
      <p className="svc-desc">{f?.desc ?? (isOptional(s.name) ? 'Nube emulada (opcional): necesita tu LOCALSTACK_AUTH_TOKEN en el .env.' : 'Servicio del laboratorio.')}</p>
      <div className="svc-meta">
        <span><code>{s.name}</code></span>
        <span>Memoria <b>{up ? formatMem(s.mem_mb) : '-'}</b></span>
        <span>Activo hace <b>{up ? formatUptime(s.uptime_s) : '-'}</b></span>
      </div>
      <div className="svc-actions">
        {!up && <button type="button" className="btn btn-sm btn-primary" aria-label={`Iniciar ${s.name}`} onClick={() => onAction('start')}>Iniciar</button>}
        {up && <button type="button" className="btn btn-sm" aria-label={`Reiniciar ${s.name}`} onClick={() => onAction('restart')}>Reiniciar</button>}
        {up && !PROTECTED.has(s.name) && <button type="button" className="btn btn-sm btn-danger" aria-label={`Detener ${s.name}`} onClick={() => onAction('stop')}>Detener</button>}
        <button type="button" className="btn btn-sm" aria-label={`Ver logs de ${s.name}`} onClick={onLogs}>Logs</button>
      </div>
    </article>
  );
}

function Services() {
  const client = useClient();
  const platform = useAsync(() => client.platform(), [client], 5000);
  const [pending, setPending] = useState<{ name: string; action: ServiceAction } | null>(null);
  const [confirmStopAll, setConfirmStopAll] = useState(false);
  const [bulk, setBulk] = useState<{ done: number; total: number; label: string } | null>(null);
  const [notice, setNotice] = useState<{ tone: 'ok' | 'bad' | 'warn'; text: string } | null>(null);
  const [logsFor, setLogsFor] = useState<string | null>(null);
  const logs = useAsync(() => (logsFor ? client.serviceLogs(logsFor, 200) : Promise.resolve({ lines: [] })), [client, logsFor]);

  const run = async () => {
    if (!pending) return;
    const { name, action } = pending;
    setPending(null);
    try {
      await client.serviceAction(name, action);
      setNotice({ tone: 'ok', text: `${ACTION_LABEL[action]} ${name}: hecho.` });
      platform.reload();
    } catch (e) {
      if (e instanceof ApiError && e.status === 403) {
        setNotice({ tone: 'warn', text: `Servicio protegido (403): ${e.message}` });
      } else {
        setNotice({ tone: 'bad', text: `${ACTION_LABEL[action]} ${name} fallo: ${errMsg(e)}` });
      }
    }
  };

  const bulkRun = async (action: 'start' | 'stop', names: string[]) => {
    setNotice(null);
    setBulk({ done: 0, total: names.length, label: action === 'start' ? 'Levantando servicios' : 'Deteniendo servicios' });
    const failed: string[] = [];
    for (const n of names) {
      try { await client.serviceAction(n, action); } catch { failed.push(n); }
      setBulk((b) => (b ? { ...b, done: b.done + 1 } : b));
    }
    setBulk(null);
    platform.reload();
    setNotice(failed.length
      ? { tone: 'warn', text: `${action === 'start' ? 'Levantar' : 'Detener'} todo: ${names.length - failed.length} de ${names.length}. Fallaron: ${failed.join(', ')}.` }
      : { tone: 'ok', text: action === 'start' ? 'Listo: todos los servicios se estan levantando.' : 'Servicios detenidos.' });
  };

  const all = [...(platform.data?.stack.services ?? [])].sort((x, y) => orderOf(x.name) - orderOf(y.name) || x.name.localeCompare(y.name));
  const services = all.filter((s) => !isOptional(s.name));
  const stopped = services.filter((s) => s.state !== 'running');
  const running = services.filter((s) => s.state === 'running');
  const stoppable = running.filter((s) => !PROTECTED.has(s.name));
  const unhealthy = services.filter((s) => s.health === 'unhealthy').length;
  const mem = running.reduce((n, s) => n + s.mem_mb, 0);
  const profiles = platform.data?.profiles ?? [];
  const allUp = services.length > 0 && stopped.length === 0;

  return (
    <div className="stack">
      <Loading error={platform.error} loading={platform.loading && !platform.data} onRetry={platform.reload} />
      {services.length > 0 && (
        <div className="kpis">
          <Kpi label="Servicios activos" value={running.length} unit={`de ${services.length}`} sub={allUp ? 'Todo en marcha' : `${stopped.length} detenido${stopped.length === 1 ? '' : 's'}`} />
          <Kpi label="Salud" value={unhealthy === 0 ? 'Sin fallos' : `${unhealthy} con fallos`} sub="segun los chequeos de Docker" />
          <Kpi label="Memoria en uso" value={formatMem(mem)} sub="suma de los servicios activos" />
          <Kpi label="Proveedores listos" value={profiles.filter((p) => p.status === 'ready').length} unit={`de ${profiles.length}`} sub="los demas son experimentales" />
        </div>
      )}

      <section className="hero" aria-label="Control general">
        <div>
          <h2>{allUp ? 'Todo el laboratorio está en marcha' : 'Levanta el laboratorio con un clic'}</h2>
          <p className="muted">
            {bulk ? `${bulk.label}: ${bulk.done} de ${bulk.total}...` : allUp ? 'Todos los servicios estan activos.' : 'Inicia de una vez todos los servicios que estan detenidos, en el orden correcto.'}
          </p>
          {bulk && <div className="progress" role="progressbar" aria-valuemin={0} aria-valuemax={bulk.total} aria-valuenow={bulk.done}><span style={{ width: `${Math.round((bulk.done / Math.max(1, bulk.total)) * 100)}%` }} /></div>}
        </div>
        <div className="row">
          <button type="button" className="btn btn-lg btn-primary" disabled={!!bulk || stopped.length === 0} onClick={() => void bulkRun('start', stopped.map((s) => s.name))}>
            {stopped.length === 0 ? 'Todo levantado' : `Levantar todo (${stopped.length})`}
          </button>
          <button type="button" className="btn btn-lg btn-danger" disabled={!!bulk || stoppable.length === 0} onClick={() => setConfirmStopAll(true)}>Detener todo</button>
          <button type="button" className="btn btn-lg" onClick={platform.reload}>Actualizar</button>
        </div>
      </section>

      {notice && <Alert tone={notice.tone}>{notice.text}</Alert>}

      {all.length > 0 && (
        <div className="svc-grid" aria-label="Servicios del stack">
          {all.map((s) => (
            <ServiceCard key={s.name} s={s} onAction={(a) => setPending({ name: s.name, action: a })} onLogs={() => setLogsFor(s.name)} />
          ))}
        </div>
      )}

      {logsFor && (
        <Card title={`Logs de ${logsFor} (ultimas 200 lineas)`} actions={<>
          <button type="button" className="btn btn-sm" onClick={logs.reload}>Recargar</button>
          <button type="button" className="btn btn-sm" onClick={() => setLogsFor(null)}>Cerrar</button>
        </>}>
          <Loading error={logs.error} loading={logs.loading} />
          <LogView lines={logs.data?.lines ?? []} label={`Logs de ${logsFor}`} />
        </Card>
      )}
      {pending && (
        <ConfirmDialog
          title={`${ACTION_LABEL[pending.action]} ${pending.name}`}
          message={`Vas a ${ACTION_LABEL[pending.action].toLowerCase()} el servicio ${pending.name} del laboratorio. Los servicios protegidos seran rechazados por el control (403).`}
          confirmLabel={ACTION_LABEL[pending.action]}
          danger={pending.action !== 'start'}
          onConfirm={() => void run()}
          onCancel={() => setPending(null)}
        />
      )}
      {confirmStopAll && (
        <ConfirmDialog
          title="Detener todo"
          message={`Se detendran ${stoppable.length} servicios (${stoppable.map((s) => s.name).join(', ')}). El panel y su acceso siguen activos para que puedas volver a levantarlos.`}
          confirmLabel="Detener todo"
          danger
          onConfirm={() => { setConfirmStopAll(false); void bulkRun('stop', [...stoppable].reverse().map((s) => s.name)); }}
          onCancel={() => setConfirmStopAll(false)}
        />
      )}
    </div>
  );
}

function Cloud() {
  const client = useClient();
  const platform = useAsync(() => client.platform(), [client], 5000);
  const resources = useAsync(() => client.cloudResources(), [client]);
  const [provider, setProvider] = useState<'aws' | 'azure'>('aws');
  const [compute, setCompute] = useState<CloudCompute>('ecs');
  const [region, setRegion] = useState('us-east-1');
  const [confirm, setConfirm] = useState<'apply' | 'destroy' | null>(null);
  const [jobId, setJobId] = useState<string | null>(null);
  const [formError, setFormError] = useState<string | null>(null);
  const { job, error: jobError } = useJob(client, jobId, () => { platform.reload(); resources.reload(); });

  const cloud = platform.data?.cloud;
  const heavy = compute === 'eks' || compute === 'aks';
  const busy = job?.state === 'running';

  const changeProvider = (p: 'aws' | 'azure') => {
    setProvider(p);
    setCompute(COMPUTE[p][0] as CloudCompute);
    setRegion(DEFAULT_REGION[p]);
  };

  const submit = async () => {
    const action = confirm;
    setConfirm(null);
    if (!action) return;
    setFormError(null);
    try {
      const r = await client.cloud({ provider, compute, region: region.trim(), action });
      setJobId(r.job_id);
    } catch (e) {
      setFormError(e instanceof ApiError && e.status === 409 ? `Conflicto (409): ${e.message}` : errMsg(e));
    }
  };

  return (
    <Card title="Nube emulada">
      <Alert tone="warn" title="Solo una nube activa a la vez.">
        Si hay AWS activa debes destruirla antes de aplicar Azure (y viceversa). Los perfiles EKS y AKS son pesados en RAM
        (varios GB adicionales): usalos solo con memoria libre suficiente.
      </Alert>
      <Loading error={platform.error} loading={platform.loading && !platform.data} />
      {cloud && (
        <dl className="kv">
          <dt>Estado</dt><dd><Badge tone={CLOUD_TONE[cloud.state]}>{cloud.state}</Badge></dd>
          <dt>Proveedor</dt><dd>{cloud.provider}</dd>
          <dt>Computo</dt><dd>{cloud.compute || '-'}</dd>
          <dt>Region</dt><dd>{cloud.region || '-'}</dd>
          <dt>Desde</dt><dd>{formatDate(cloud.started_at)}</dd>
        </dl>
      )}
      {cloud?.last_error && <Alert tone="bad" title="Ultimo error:">{cloud.last_error}</Alert>}

      <form className="form-grid" onSubmit={(e) => e.preventDefault()}>
        <Field label="Proveedor">
          {(id) => (
            <select id={id} value={provider} onChange={(e) => changeProvider(e.target.value as 'aws' | 'azure')}>
              <option value="aws">AWS</option><option value="azure">Azure</option>
            </select>
          )}
        </Field>
        <Field label="Computo">
          {(id) => (
            <select id={id} value={compute} onChange={(e) => setCompute(e.target.value as CloudCompute)}>
              {COMPUTE[provider].map((c) => <option key={c} value={c}>{c}</option>)}
            </select>
          )}
        </Field>
        <Field label="Region">
          {(id) => <input id={id} value={region} onChange={(e) => setRegion(e.target.value)} maxLength={40} />}
        </Field>
        <div className="row end">
          <button type="button" className="btn btn-primary" disabled={busy || !region.trim()} onClick={() => setConfirm('apply')}>Aplicar</button>
          <button type="button" className="btn btn-danger" disabled={busy} onClick={() => setConfirm('destroy')}>Destruir</button>
        </div>
      </form>
      {heavy && <Alert tone="warn">Has elegido {compute.toUpperCase()}: perfil pesado en memoria.</Alert>}
      {cloud && cloud.provider !== 'none' && cloud.state !== 'down' && cloud.provider !== provider && (
        <Alert tone="info">Hay una nube {cloud.provider} activa: aplicar {provider} devolvera 409 hasta destruirla.</Alert>
      )}
      {formError && <Alert tone="bad">{formError}</Alert>}

      {jobId && (
        <div className="stack">
          <h3>Job {jobId} {job && <Badge tone={job.state === 'ok' ? 'ok' : job.state === 'error' ? 'bad' : 'info'}>{job.state}</Badge>}</h3>
          {jobError && <Alert tone="bad">{jobError}</Alert>}
          <LogView lines={job?.log_tail ?? []} label="Progreso del job de nube" />
        </div>
      )}

      <h3>Recursos desplegados {resources.data?.provider && resources.data.provider !== 'none' ? `(${resources.data.provider})` : ''}</h3>
      <Loading error={resources.error} loading={resources.loading} />
      <DataTable rows={(resources.data?.resources ?? []) as unknown as Record<string, unknown>[]} caption="Recursos de nube" empty="Sin recursos desplegados." />

      {confirm && (
        <ConfirmDialog
          title={confirm === 'apply' ? 'Aplicar nube' : 'Destruir nube'}
          message={`${confirm === 'apply' ? 'Aplicar' : 'Destruir'} ${provider} / ${compute} en ${region}. ${heavy && confirm === 'apply' ? 'Atencion: perfil pesado en RAM.' : ''}`}
          confirmLabel={confirm === 'apply' ? 'Aplicar' : 'Destruir'}
          danger={confirm === 'destroy'}
          onConfirm={() => void submit()}
          onCancel={() => setConfirm(null)}
        />
      )}
    </Card>
  );
}

function Profiles() {
  const client = useClient();
  const platform = useAsync(() => client.platform(), [client]);
  return (
    <Card title="Perfiles de proveedor">
      <Loading error={platform.error} loading={platform.loading} />
      <ul className="chips">
        {(platform.data?.profiles ?? []).map((p) => (
          <li key={p.name}>{p.name} <Badge tone={PROFILE_TONE[p.status]}>{p.status}</Badge></li>
        ))}
      </ul>
      <p className="muted">experimental: puntos abiertos por cerrar con fuente primaria; planned: aun sin implementar.</p>
    </Card>
  );
}

export default function PlatformPage() {
  return (
    <div className="stack">
      <div className="page-head">
        <div>
          <h1>Plataforma</h1>
          <p className="muted">Estado del laboratorio y sus servicios. Todos los datos son falsos.</p>
        </div>
      </div>
      <Services />
      <Cloud />
      <Profiles />
    </div>
  );
}
