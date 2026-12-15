import { useState } from 'react';
import { useClient } from '../api/context';
import type { AccessMerchant } from '../api/types';
import { useAsync } from '../lib/hooks';
import { maskSecret } from '../lib/format';
import { Alert, Card, CopyButton, Loading } from '../components/ui';

function MerchantRow({ m }: { m: AccessMerchant }) {
  const [shown, setShown] = useState(false);
  return (
    <tr>
      <th scope="row">{m.name}</th>
      <td>{m.profile}</td>
      <td><code aria-label={shown ? 'Clave visible' : 'Clave oculta'}>{shown ? m.api_key : maskSecret(m.api_key)}</code></td>
      <td>
        <div className="row">
          <button type="button" className="btn btn-sm" aria-pressed={shown} aria-label={`${shown ? 'Ocultar' : 'Revelar'} clave de ${m.name}`} onClick={() => setShown((s) => !s)}>
            {shown ? 'Ocultar' : 'Revelar'}
          </button>
          <CopyButton value={m.api_key} label={`Copiar clave de ${m.name}`} />
        </div>
      </td>
    </tr>
  );
}

export default function AccessPage() {
  const client = useClient();
  const access = useAsync(() => client.access(), [client]);
  const a = access.data;
  return (
    <div className="stack">
      <h1>Comercios</h1>
      <p className="muted">Las URLs y las claves de los comercios virtuales para integrar tu herramienta o tu app de prueba.</p>
      <Alert tone="warn" title="Solo este entorno.">
        Estas URLs y claves son de laboratorio. Usarlas contra sistemas ajenos queda fuera del alcance de PayLab.
      </Alert>
      <Loading error={access.error} loading={access.loading} onRetry={access.reload} />
      {a && (
        <>
          <Card title="URLs">
            <ul className="plain">
              <li>Edge (checkout y API): <code>{a.edge_url}</code> <CopyButton value={a.edge_url} label="Copiar URL del edge" /></li>
              <li>Control (este panel): <code>{a.control_url}</code> <CopyButton value={a.control_url} label="Copiar URL de control" /></li>
            </ul>
          </Card>
          <details className="advanced"><summary>Para herramientas externas: rutas de logs</summary><Card title="Logs">
            <ul className="plain">
              {a.log_files.map((f) => <li key={f}><code>{f}</code> <CopyButton value={f} label={`Copiar ruta ${f}`} /></li>)}
            </ul>
          </Card>
          <Card title="Eventos registrados">
            <ul className="chips">{a.events.map((e) => <li key={e}><code>{e}</code></li>)}</ul>
          </Card></details>
          <Card title="Credenciales de comercio (laboratorio)">
            <p className="muted">Ocultas por defecto. Son claves falsas validas solo en este laboratorio.</p>
            <div className="table-wrap" role="region" aria-label="Credenciales de comercio" tabIndex={0}>
              <table>
                <thead><tr><th scope="col">Comercio</th><th scope="col">Perfil</th><th scope="col">API key</th><th scope="col">Acciones</th></tr></thead>
                <tbody>{a.merchants.map((m) => <MerchantRow key={`${m.name}-${m.api_key}`} m={m} />)}</tbody>
              </table>
            </div>
          </Card>
        </>
      )}
    </div>
  );
}
