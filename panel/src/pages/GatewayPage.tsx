import { useState } from 'react';
import { useClient } from '../api/context';
import type { AccessMerchant } from '../api/types';
import { useAsync } from '../lib/hooks';
import { maskSecret } from '../lib/format';
import { GATEWAY_INFO, PROFILE_STATUS_LABEL, PROFILE_STATUS_TONE, gatewayTitle } from '../lib/gateways';
import { Alert, Badge, Card, CopyButton, Loading } from '../components/ui';
import { Launcher } from '../components/Launcher';
import { LivePayments } from '../components/LivePayments';

type Tab = 'start' | 'live';

function MerchantRow({ m }: { m: AccessMerchant }) {
  const [shown, setShown] = useState(false);
  return (
    <tr>
      <th scope="row">{m.name}</th>
      <td><code aria-label={shown ? 'Clave visible' : 'Clave oculta'}>{shown ? m.api_key : maskSecret(m.api_key)}</code></td>
      <td>
        <div className="row">
          <button type="button" className="btn btn-sm" aria-pressed={shown} aria-label={`${shown ? 'Ocultar' : 'Revelar'} clave de ${m.name}`} onClick={() => setShown(!shown)}>
            {shown ? 'Ocultar' : 'Revelar'}
          </button>
          <CopyButton value={m.api_key} label={`Copiar clave de ${m.name}`} />
        </div>
      </td>
    </tr>
  );
}

/** Pantalla de una pasarela: configurar y arrancar, y ver la ejecución en vivo. */
export default function GatewayPage({ name }: { name: string }) {
  const client = useClient();
  const plat = useAsync(() => client.platform(), [client]);
  const access = useAsync(() => client.access(), [client]);
  const [tab, setTab] = useState<Tab>('start');
  const profile = plat.data?.profiles.find((p) => p.name === name);
  const merchants = (access.data?.merchants ?? []).filter((m) => m.profile === name);
  const info = GATEWAY_INFO[name];

  return (
    <div className="stack">
      <a className="back" href="#/gateways">← Pasarelas</a>
      <div className="page-head">
        <div>
          <h1>{gatewayTitle(name)}</h1>
          <p className="muted">{info?.desc ?? 'Perfil del laboratorio.'}</p>
        </div>
        {profile && <Badge tone={PROFILE_STATUS_TONE[profile.status]}>{PROFILE_STATUS_LABEL[profile.status]}</Badge>}
      </div>

      <Loading error={plat.error} loading={plat.loading && !plat.data} onRetry={plat.reload} />
      {plat.data && !profile && <Alert tone="bad">No existe la pasarela «{name}».</Alert>}
      {profile?.status === 'planned' && <Alert tone="warn" title="Todavía no disponible">Esta pasarela aún no tiene driver. Puedes revisarla, pero no lanzar pagos.</Alert>}

      {profile && profile.status !== 'planned' && (
        <>
          <div role="tablist" aria-label="Secciones de la pasarela" className="tabs">
            <button type="button" role="tab" aria-selected={tab === 'start'} className={`tab${tab === 'start' ? ' active' : ''}`} onClick={() => setTab('start')}>Configurar y arrancar</button>
            <button type="button" role="tab" aria-selected={tab === 'live'} className={`tab${tab === 'live' ? ' active' : ''}`} onClick={() => setTab('live')}>Ejecución en vivo</button>
          </div>

          {/* Se oculta, no se desmonta: el resultado del escenario sobrevive al cambiar de pestaña. */}
          <div className="stack" hidden={tab !== 'start'}>
              <Card title="Comercio y credenciales" actions={access.data ? <code>{access.data.edge_url}</code> : undefined}>
                <Loading error={access.error} loading={access.loading && !access.data} onRetry={access.reload} />
                {access.data && merchants.length === 0 && <p className="muted">Esta pasarela no tiene comercios configurados.</p>}
                {merchants.length > 0 && (
                  <>
                    <p className="muted small">Claves falsas, válidas solo en este laboratorio. Ocultas por defecto.</p>
                    <div className="table-wrap" role="region" aria-label="Comercios de la pasarela" tabIndex={0}>
                      <table>
                        <thead><tr><th scope="col">Comercio</th><th scope="col">API key</th><th scope="col">Acciones</th></tr></thead>
                        <tbody>{merchants.map((m) => <MerchantRow key={`${m.name}-${m.api_key}`} m={m} />)}</tbody>
                      </table>
                    </div>
                  </>
                )}
              </Card>
              <Launcher profile={name} />
          </div>

          {tab === 'live' && <LivePayments profile={name} />}
        </>
      )}
    </div>
  );
}
