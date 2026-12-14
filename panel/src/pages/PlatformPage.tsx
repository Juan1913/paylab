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

function Services() {
  const client = useClient();
  const platform = useAsync(() => client.platform(), [client], 5000);
  const [pending, setPending] = useState<{ name: string; action: ServiceAction } | null>(null);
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

  const services = platform.data?.stack.services ?? [];
  return (
    <Card title="Servicios" actions={<button type="button" className="btn btn-sm" onClick={platform.reload}>Actualizar</button>}>
      <Loading error={platform.error} loading={platform.loading && !platform.data} onRetry={platform.reload} />
      {notice && <Alert tone={notice.tone}>{notice.text}</Alert>}
      {services.length > 0 && (
        <div className="table-wrap" role="region" aria-label="Servicios del stack" tabIndex={0}>
          <table>
            <thead>
              <tr><th scope="col">Servicio</th><th scope="col">Estado</th><th scope="col">Salud</th><th scope="col">Memoria</th><th scope="col">Uptime</th><th scope="col">Acciones</th></tr>
            </thead>
            <tbody>
              {services.map((s) => (
                <tr key={s.name}>
                  <th scope="row">{s.name}</th>
                  <td><Badge tone={svcTone(s)}>{s.state}</Badge></td>
                  <td>{s.health === 'none' ? '-' : s.health}</td>
                  <td>{formatMem(s.mem_mb)}</td>
                  <td>{formatUptime(s.uptime_s)}</td>
                  <td>
                    <div className="row">
                      {(['start', 'stop', 'restart'] as const).map((a) => (
                        <button key={a} type="button" className="btn btn-sm" aria-label={`${ACTION_LABEL[a]} ${s.name}`} onClick={() => setPending({ name: s.name, action: a })}>
                          {ACTION_LABEL[a]}
                        </button>
                      ))}
                      <button type="button" className="btn btn-sm" aria-label={`Ver logs de ${s.name}`} onClick={() => setLogsFor(s.name)}>Logs</button>
                    </div>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {logsFor && (
        <div className="stack">
          <div className="row between">
            <h3>Logs de {logsFor} (ultimas 200 lineas)</h3>
            <div className="row">
              <button type="button" className="btn btn-sm" onClick={logs.reload}>Recargar</button>
              <button type="button" className="btn btn-sm" onClick={() => setLogsFor(null)}>Cerrar</button>
            </div>
          </div>
          <Loading error={logs.error} loading={logs.loading} />
          <LogView lines={logs.data?.lines ?? []} label={`Logs de ${logsFor}`} />
        </div>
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
    </Card>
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
      <h1>Plataforma</h1>
      <Services />
      <Cloud />
      <Profiles />
    </div>
  );
}
