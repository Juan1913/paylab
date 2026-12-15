import { useClient } from '../api/context';
import { useAsync } from '../lib/hooks';
import { GATEWAY_INFO, PROFILE_STATUS_LABEL, PROFILE_STATUS_TONE, gatewayTitle } from '../lib/gateways';
import { Badge, Loading } from '../components/ui';

export default function GatewaysPage() {
  const client = useClient();
  const plat = useAsync(() => client.platform(), [client]);
  const access = useAsync(() => client.access(), [client]);
  const profiles = plat.data?.profiles ?? [];
  const merchantsOf = (name: string) => (access.data?.merchants ?? []).filter((m) => m.profile === name).length;

  return (
    <div className="stack">
      <div className="page-head">
        <div>
          <h1>Pasarelas</h1>
          <p className="muted">Elige una pasarela para configurar su comercio, lanzar pagos y ver cómo avanzan.</p>
        </div>
      </div>
      <Loading error={plat.error} loading={plat.loading && !plat.data} onRetry={plat.reload} />
      <ul className="gw-grid">
        {profiles.map((p) => {
          const open = p.status !== 'planned';
          const info = GATEWAY_INFO[p.name];
          return (
            <li key={p.name} className={`gw${open ? '' : ' is-off'}`}>
              <div className="gw-top">
                <span className="gw-name">{gatewayTitle(p.name)}</span>
                <Badge tone={PROFILE_STATUS_TONE[p.status]}>{PROFILE_STATUS_LABEL[p.status]}</Badge>
              </div>
              <p className="muted small">{info?.desc ?? 'Perfil del laboratorio.'}</p>
              <div className="gw-foot">
                <span className="muted small">{merchantsOf(p.name)} comercio(s)</span>
                {open ? (
                  <a className="btn btn-primary btn-sm" href={`#/gateway/${encodeURIComponent(p.name)}`} aria-label={`Abrir ${gatewayTitle(p.name)}`}>Abrir</a>
                ) : (
                  <span className="btn btn-sm" aria-disabled="true">Próximamente</span>
                )}
              </div>
            </li>
          );
        })}
      </ul>
    </div>
  );
}
