import { useState } from 'react';
import { useClient } from '../api/context';
import { useAsync } from '../lib/hooks';
import { formatMoney, formatNumber, formatPercent } from '../lib/format';
import { PAYMENT_LABEL, PAYMENT_STATUSES } from '../lib/gateways';
import { BarChart, Card, Loading } from '../components/ui';
import { Stat } from '../components/Stat';
import { LivePayments } from '../components/LivePayments';
import { RateLimits } from '../components/RateLimits';

function Summary() {
  const client = useClient();
  const [auto, setAuto] = useState(true);
  const stats = useAsync(() => client.stats(), [client], auto ? 2000 : 0);
  const s = stats.data;
  return (
    <Card
      title="Resumen"
      actions={<label className="inline"><input type="checkbox" checked={auto} onChange={(e) => setAuto(e.target.checked)} /> En vivo</label>}
    >
      <Loading error={stats.error} loading={stats.loading && !s} onRetry={stats.reload} />
      {s && (
        <>
          <div className="stats">
            <Stat label="Tasa de aprobación" value={s.approval_rate == null ? 'Sin datos' : formatPercent(s.approval_rate)} />
            <Stat label="Bloqueos de fraude" value={formatNumber(s.fraud_blocks)} />
            <Stat label="Webhooks entregados" value={formatNumber(s.webhooks.delivered)} />
            <Stat label="Webhooks pendientes" value={formatNumber(s.webhooks.pending)} />
            <Stat label="Webhooks fallidos" value={formatNumber(s.webhooks.failed)} />
          </div>
          <div className="grid2">
            <div>
              <h3>Pagos por estado</h3>
              <BarChart
                label="Pagos por estado"
                data={PAYMENT_STATUSES.filter((st) => (s.sessions_by_status[st] ?? 0) > 0).map((st) => ({ label: PAYMENT_LABEL[st], value: s.sessions_by_status[st] ?? 0 }))}
              />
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

export default function ExecutionPage() {
  return (
    <div className="stack">
      <div className="page-head">
        <div>
          <h1>Ejecución</h1>
          <p className="muted">Todo lo que pasa en la pasarela, en vivo: pagos, webhooks y bloqueos de todas las pasarelas.</p>
        </div>
      </div>
      <Summary />
      <LivePayments />
      <details className="advanced">
        <summary>Ajustes del núcleo</summary>
        <RateLimits />
      </details>
    </div>
  );
}
