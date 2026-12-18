import { useEffect, useRef, useState } from 'react';
import { ApiError } from '../api/client';
import { useClient } from '../api/context';
import type { ServiceAction, ServiceInfo } from '../api/types';
import { errMsg, useAsync } from '../lib/hooks';
import { formatMem, formatUptime } from '../lib/format';
import { Alert, Badge, Card, ConfirmDialog, CopyButton, Loading, LogView, type Tone } from '../components/ui';

const ACTION_LABEL: Record<ServiceAction, string> = { start: 'Iniciar', stop: 'Detener', restart: 'Reiniciar' };

function svcTone(s: ServiceInfo): Tone {
  if (s.state === 'running') return s.health === 'unhealthy' ? 'bad' : s.health === 'starting' ? 'warn' : 'ok';
  if (s.state === 'restarting') return 'warn';
  return 'muted';
}

const FRIENDLY: Record<string, { title: string; desc: string }> = {
  db: { title: 'Base de datos', desc: 'PostgreSQL con los pagos y el libro contable.' },
  issuer: { title: 'Emisor ISO 8583', desc: 'Banco emisor simulado: saldos, límites y latencias.' },
  acquirer: { title: 'Adquirente', desc: 'Autoriza los pagos y habla ISO 8583 con el emisor.' },
  core: { title: 'Núcleo de pagos', desc: 'La pasarela: sesiones, checkout, 3DS y webhooks.' },
  waf: { title: 'WAF y TLS', desc: 'Entrada pública (HTTPS, puerto 8443): ModSecurity con reglas OWASP CRS en modo bloqueo.' },
  edge: { title: 'Proxy interno (edge)', desc: 'Detrás del WAF: límite de tasa por IP y ruteo hacia el núcleo.' },
  merchantsim: { title: 'Comercios simulados', desc: 'Genera tráfico de pago y recibe los webhooks.' },
  control: { title: 'Control', desc: 'La API que usa este panel.' },
  panelproxy: { title: 'Acceso al panel', desc: 'Sirve este panel en el puerto 8090.' },
  dockerproxy: { title: 'Docker seguro', desc: 'Filtro de acceso a Docker para el control.' },
};
const ORDER = ['db', 'issuer', 'acquirer', 'core', 'edge', 'waf', 'merchantsim'];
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

const SYSTEM_NOTE = 'Lo gestiona el sistema (lo usa este panel o guarda datos): no se controla desde aquí';
const HEALTH: Record<string, string> = { healthy: 'Sana', unhealthy: 'Con fallos', starting: 'Arrancando', none: 'Sin dato' };

/** Arrancando: lo pedimos desde el panel y aun no esta sano, o Docker lo marca como arrancando/reiniciando. */
function isInitializing(s: ServiceInfo, booting: number | null): boolean {
  return booting != null || s.state === 'restarting' || (s.state === 'running' && s.health === 'starting');
}

/** Docker no da un % de avance: la barra indica «en curso» y los segundos transcurridos. */
function BootBar({ name, seconds }: { name: string; seconds: number }) {
  return (
    <div className="boot">
      <div className="boot-bar" role="progressbar" aria-label={`Iniciando ${name}`} aria-valuetext={`Iniciando, ${seconds} segundos`}><span /></div>
      <span className="boot-text">Iniciando… {seconds} s</span>
    </div>
  );
}

function ServiceCard({ s, booting, now, onAction, onLogs }: { s: ServiceInfo; booting: number | null; now: number; onAction: (a: ServiceAction) => void; onLogs: () => void }) {
  const tone = svcTone(s);
  const up = s.state === 'running';
  const f = FRIENDLY[s.name];
  const init = isInitializing(s, booting);
  const status = init ? 'Iniciando' : up ? (s.health === 'unhealthy' ? 'Con fallos' : 'Activo') : s.state === 'restarting' ? 'Reiniciando' : 'Detenido';
  const managed = s.managed;
  const seconds = booting != null ? Math.max(0, Math.floor((now - booting) / 1000)) : s.uptime_s;
  return (
    <article className={`svc${up ? '' : ' is-down'}${init ? ' is-booting' : ''}`} aria-label={f?.title ?? s.name}>
      <header className="svc-head">
        <span className={`dot dot-${init ? 'warn' : tone === 'muted' ? 'off' : tone}`} aria-hidden="true" />
        <div className="svc-title">
          <h3>{f?.title ?? s.name}</h3>
          <code>{s.name}</code>
        </div>
        <Badge tone={init ? 'warn' : tone}>{status}</Badge>
      </header>
      <p className="svc-desc">{f?.desc ?? 'Servicio del laboratorio.'}</p>
      {init && <BootBar name={s.name} seconds={seconds} />}
      <dl className="svc-stats">
        <div><dt>Memoria</dt><dd>{up ? formatMem(s.mem_mb) : '—'}</dd></div>
        <div><dt>Activo</dt><dd>{up ? formatUptime(s.uptime_s) : '—'}</dd></div>
        <div><dt>Salud</dt><dd>{up ? HEALTH[s.health] ?? s.health : '—'}</dd></div>
      </dl>
      <footer className="svc-actions">
        {up
          ? <button type="button" className="btn btn-sm" aria-label={`Reiniciar ${s.name}`} disabled={init || !managed} title={managed ? undefined : SYSTEM_NOTE} onClick={() => onAction('restart')}>Reiniciar</button>
          : <button type="button" className="btn btn-sm btn-primary" aria-label={`Iniciar ${s.name}`} disabled={init || !managed} title={managed ? undefined : SYSTEM_NOTE} onClick={() => onAction('start')}>Iniciar</button>}
        <button
          type="button"
          className="btn btn-sm btn-danger"
          aria-label={`Detener ${s.name}`}
          disabled={!up || !managed || init}
          title={managed ? undefined : SYSTEM_NOTE}
          onClick={() => onAction('stop')}
        >Detener</button>
        <button type="button" className="btn btn-sm" aria-label={`Ver logs de ${s.name}`} onClick={onLogs}>Logs</button>
      </footer>
    </article>
  );
}

function Services() {
  const client = useClient();
  // name -> instante en que se pidio iniciar; sale cuando el servicio esta sano.
  const [booting, setBooting] = useState<Record<string, number>>({});
  const anyBooting = Object.keys(booting).length > 0;
  const platform = useAsync(() => client.platform(), [client], anyBooting ? 1500 : 5000);
  const [now, setNow] = useState(() => Date.now());
  const servicesRef = useRef<ServiceInfo[]>([]);
  useEffect(() => { servicesRef.current = platform.data?.stack.services ?? []; }, [platform.data]);
  useEffect(() => {
    if (!anyBooting) return;
    const id = window.setInterval(() => {
      const t = Date.now();
      setNow(t); // refresca los segundos transcurridos
      setBooting((b) => {
        const next = { ...b };
        let changed = false;
        for (const [name, since] of Object.entries(b)) {
          const s = servicesRef.current.find((x) => x.name === name);
          const age = t - since;
          // listo: corriendo y sin «starting» (sin healthcheck queda en «none»). Tope de seguridad: 3 min.
          if ((s && s.state === 'running' && s.health !== 'starting' && age > 2500) || age > 180000) { delete next[name]; changed = true; }
        }
        return changed ? next : b;
      });
    }, 1000);
    return () => window.clearInterval(id);
  }, [anyBooting]);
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
      if (action !== 'stop') { setNow(Date.now()); setBooting((b) => ({ ...b, [name]: Date.now() })); }
      setNotice({ tone: 'ok', text: action === 'stop' ? `${ACTION_LABEL[action]} ${name}: hecho.` : `${ACTION_LABEL[action]} ${name}: arrancando…` });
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
      try {
        await client.serviceAction(n, action);
        if (action === 'start') setBooting((b) => ({ ...b, [n]: Date.now() }));
      } catch { failed.push(n); }
      setBulk((b) => (b ? { ...b, done: b.done + 1 } : b));
    }
    setBulk(null);
    platform.reload();
    setNotice(failed.length
      ? { tone: 'warn', text: `${action === 'start' ? 'Levantar' : 'Detener'} todo: ${names.length - failed.length} de ${names.length}. Fallaron: ${failed.join(', ')}.` }
      : { tone: 'ok', text: action === 'start' ? 'Listo: todos los servicios se estan levantando.' : 'Servicios detenidos.' });
  };

  const services = [...(platform.data?.stack.services ?? [])].sort((x, y) => orderOf(x.name) - orderOf(y.name) || x.name.localeCompare(y.name));
  const stopped = services.filter((s) => s.state !== 'running' && s.managed);
  const running = services.filter((s) => s.state === 'running');
  const stoppable = running.filter((s) => s.managed);
  const unhealthy = services.filter((s) => s.health === 'unhealthy').length;
  const mem = running.reduce((n, s) => n + s.mem_mb, 0);
  const initializing = services.filter((s) => isInitializing(s, booting[s.name] ?? null));
  const allUp = services.length > 0 && stopped.length === 0 && initializing.length === 0;

  return (
    <div className="stack">
      <Loading error={platform.error} loading={platform.loading && !platform.data} onRetry={platform.reload} />
      {services.length > 0 && (
        <div className="kpis">
          <Kpi label="Servicios activos" value={running.length} unit={`de ${services.length}`} />
          <Kpi label="Con fallos" value={unhealthy} sub={unhealthy === 0 ? 'todo sano' : 'revisa sus logs'} />
          <Kpi label="Memoria en uso" value={formatMem(mem)} sub="suma de los servicios activos" />
        </div>
      )}

      <section className="toolbar" aria-label="Control general">
        <div className="toolbar-text">
          <strong>{initializing.length > 0 ? `Iniciando ${initializing.length} servicio${initializing.length === 1 ? '' : 's'}` : allUp ? 'Laboratorio en marcha' : `${stopped.length} servicio${stopped.length === 1 ? '' : 's'} detenido${stopped.length === 1 ? '' : 's'}`}</strong>
          <span className="muted">
            {bulk ? `${bulk.label}: ${bulk.done} de ${bulk.total}…` : initializing.length > 0 ? 'Esperando a que estén sanos. Puedes seguir el avance en cada tarjeta.' : allUp ? `${running.length} de ${services.length} activos${unhealthy ? `, ${unhealthy} con fallos` : ', sin fallos'}.` : 'Levántalos todos en el orden correcto.'}
          </span>
          {bulk && <div className="progress" role="progressbar" aria-valuemin={0} aria-valuemax={bulk.total} aria-valuenow={bulk.done}><span style={{ width: `${Math.round((bulk.done / Math.max(1, bulk.total)) * 100)}%` }} /></div>}
        </div>
        <div className="toolbar-actions">
          {stopped.length > 0 && <button type="button" className="btn btn-primary" disabled={!!bulk} onClick={() => void bulkRun('start', stopped.map((s) => s.name))}>Levantar todo ({stopped.length})</button>}
          {running.length > 0 && <button type="button" className="btn btn-danger" disabled={!!bulk || stoppable.length === 0} onClick={() => setConfirmStopAll(true)}>Detener todo</button>}
          <button type="button" className="btn" onClick={platform.reload}>Actualizar</button>
        </div>
      </section>

      {notice && <Alert tone={notice.tone}>{notice.text}</Alert>}

      {services.length > 0 && (
        <div className="svc-grid" aria-label="Servicios del stack">
          {services.map((s) => (
            <ServiceCard key={s.name} s={s} booting={booting[s.name] ?? null} now={now} onAction={(a) => setPending({ name: s.name, action: a })} onLogs={() => setLogsFor(s.name)} />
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

/** Para herramientas externas (SIEM, logs): rutas y eventos del laboratorio. */
function Logs() {
  const client = useClient();
  const access = useAsync(() => client.access(), [client]);
  const a = access.data;
  return (
    <details className="advanced">
      <summary>Logs y eventos para herramientas externas</summary>
      <Loading error={access.error} loading={access.loading && !a} onRetry={access.reload} />
      {a && (
        <div className="stack">
          <Card title="Rutas de logs">
            <ul className="plain">
              {a.log_files.map((f) => <li key={f}><code>{f}</code> <CopyButton value={f} label={`Copiar ruta ${f}`} /></li>)}
            </ul>
          </Card>
          <Card title="Eventos registrados">
            <ul className="chips">{a.events.map((e) => <li key={e}><code>{e}</code></li>)}</ul>
          </Card>
        </div>
      )}
    </details>
  );
}

export default function PlatformPage() {
  return (
    <div className="stack">
      <div className="page-head">
        <div>
          <h1>Servicios</h1>
          <p className="muted">Levanta, detén y revisa cada parte de la pasarela. Todos los datos son falsos.</p>
        </div>
      </div>
      <Services />
      <Logs />
    </div>
  );
}
