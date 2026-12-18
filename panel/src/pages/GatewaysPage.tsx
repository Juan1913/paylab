import { useEffect, useState } from 'react';
import { useClient } from '../api/context';
import type { GatewaySummary, ProviderProfile, ServiceInfo } from '../api/types';
import { useAsync } from '../lib/hooks';
import { formatAgo, formatNumber, formatPercent } from '../lib/format';
import { GATEWAY_INFO, gatewayTitle } from '../lib/gateways';
import { Badge, Loading, type Tone } from '../components/ui';

/** Una pasarela está «en uso» si recibió un pago en los últimos 10 minutos. */
const BUSY_MS = 10 * 60 * 1000;

type GwState = 'busy' | 'ready' | 'booting' | 'nomerchant' | 'stopped' | 'planned';
const STATE_LABEL: Record<GwState, string> = { busy: 'En uso', ready: 'Lista', booting: 'Iniciando', nomerchant: 'Sin comercio', stopped: 'Detenida', planned: 'Próximamente' };
const STATE_TONE: Record<GwState, Tone> = { busy: 'ok', ready: 'info', booting: 'warn', nomerchant: 'warn', stopped: 'bad', planned: 'muted' };
const STATE_RANK: Record<GwState, number> = { busy: 0, ready: 1, booting: 2, nomerchant: 3, stopped: 4, planned: 5 };

function stateOf(p: ProviderProfile, g: GatewaySummary | undefined, core: ServiceInfo | undefined, now: number): GwState {
  if (p.status === 'planned') return 'planned';
  if (!core || core.state !== 'running') return 'stopped';
  if (core.health === 'starting') return 'booting';
  if (!g || g.merchants.length === 0) return 'nomerchant';
  if (g.last_payment && now - Date.parse(g.last_payment) < BUSY_MS) return 'busy';
  return 'ready';
}

function Metric({ label, value }: { label: string; value: string }) {
  return <div><dt>{label}</dt><dd>{value}</dd></div>;
}

function Summary({ label, value, unit, sub }: { label: string; value: string | number; unit?: string; sub?: string }) {
  return (
    <div className="kpi">
      <div className="kpi-label">{label}</div>
      <div className="kpi-value">{value}{unit && <small> {unit}</small>}</div>
      {sub && <div className="kpi-sub">{sub}</div>}
    </div>
  );
}

export default function GatewaysPage() {
  const client = useClient();
  const plat = useAsync(() => client.platform(), [client], 5000);
  const gws = useAsync(() => client.gateways(), [client], 5000);
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const id = window.setInterval(() => setNow(Date.now()), 5000); // «hace X min» y «en uso» se mantienen al dia
    return () => window.clearInterval(id);
  }, []);
  const profiles = plat.data?.profiles ?? [];
  const core = plat.data?.stack.services.find((s) => s.name === 'core');
  const summaryOf = (name: string) => (gws.data ?? []).find((g) => g.profile === name);

  const rows = profiles
    .map((p, i) => ({ p, g: summaryOf(p.name), i, st: stateOf(p, summaryOf(p.name), core, now) }))
    .sort((a, b) => STATE_RANK[a.st] - STATE_RANK[b.st] || a.i - b.i);
  const active = rows.filter((r) => r.st === 'busy' || r.st === 'ready').length;
  const withMerchant = rows.filter((r) => r.st !== 'planned' && (r.g?.merchants.length ?? 0) > 0).length;
  const operable = rows.filter((r) => r.st !== 'planned').length;
  const payments = (gws.data ?? []).reduce((n, g) => n + g.payments, 0);
  const approved = (gws.data ?? []).reduce((n, g) => n + g.approved, 0);
  const declined = (gws.data ?? []).reduce((n, g) => n + g.declined, 0);
  const ratio = approved + declined > 0 ? approved / (approved + declined) : null;

  return (
    <div className="stack">
      <div className="page-head">
        <div>
          <h1>Pasarelas</h1>
          <p className="muted">Elige una pasarela para configurar su comercio, lanzar pagos y ver cómo avanzan.</p>
        </div>
      </div>
      <Loading error={plat.error ?? gws.error} loading={plat.loading && !plat.data} onRetry={() => { plat.reload(); gws.reload(); }} />
      {profiles.length > 0 && (
        <div className="kpis">
          <Summary label="Pasarelas activas" value={active} unit={`de ${operable}`} sub={core?.state === 'running' ? 'núcleo en marcha' : 'núcleo detenido'} />
          <Summary label="Con comercio" value={withMerchant} unit={`de ${operable}`} sub={withMerchant === operable ? 'todas configuradas' : 'faltan por configurar'} />
          <Summary label="Pagos procesados" value={formatNumber(payments)} sub="en todas las pasarelas" />
          <Summary label="Aprobación" value={ratio == null ? '—' : formatPercent(ratio)} sub="aprobados sobre resueltos" />
        </div>
      )}
      <ul className="gw-grid">
        {rows.map(({ p, g, st }) => {
          const open = st !== 'planned';
          const merchants = g?.merchants ?? [];
          const resolved = (g?.approved ?? 0) + (g?.declined ?? 0);
          return (
            <li key={p.name} className={`gw gw-${st}`}>
              <header className="gw-head">
                <span className="gw-icon" aria-hidden="true">{gatewayTitle(p.name).charAt(0)}</span>
                <div className="gw-title">
                  <h3>{gatewayTitle(p.name)}</h3>
                  <span className="muted small">{p.status === 'experimental' ? 'Experimental' : p.status === 'ready' ? 'Estable' : 'En desarrollo'}</span>
                </div>
                <Badge tone={STATE_TONE[st]}>{STATE_LABEL[st]}</Badge>
              </header>
              <p className="gw-desc">{GATEWAY_INFO[p.name]?.desc ?? 'Perfil del laboratorio.'}</p>
              <div className="gw-merchants">
                <span className="gw-label">Comercios</span>
                {merchants.length > 0
                  ? <ul>{merchants.map((m) => <li key={m}>{m}</li>)}</ul>
                  : <span className={st === 'planned' ? 'muted small' : 'gw-warn'}>{st === 'planned' ? 'Aún sin comercios' : 'Sin comercio configurado'}</span>}
              </div>
              <dl className="metrics">
                <Metric label="Pagos" value={formatNumber(g?.payments ?? 0)} />
                <Metric label="Aprobación" value={resolved > 0 ? formatPercent((g?.approved ?? 0) / resolved, 0) : '—'} />
                <Metric label="Último pago" value={formatAgo(g?.last_payment)} />
              </dl>
              <footer className="gw-foot">
                {open ? (
                  <a className="btn btn-primary btn-sm" href={`#/gateway/${encodeURIComponent(p.name)}`} aria-label={`Abrir ${gatewayTitle(p.name)}`}>Abrir</a>
                ) : (
                  <span className="btn btn-sm" aria-disabled="true">Próximamente</span>
                )}
              </footer>
            </li>
          );
        })}
      </ul>
    </div>
  );
}
