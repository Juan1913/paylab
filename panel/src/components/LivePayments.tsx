import { useState } from 'react';
import { useClient } from '../api/context';
import type { Payment, PaymentStatus, Webhook } from '../api/types';
import { useAsync } from '../lib/hooks';
import { PAYMENT_LABEL, PAYMENT_STATUSES, PAY_TONE } from '../lib/gateways';
import { formatDate, formatMoney, formatNumber } from '../lib/format';
import { Badge, Card, Loading, type Tone } from './ui';

const LIVE_MS = 2000;
const WH_TONE: Record<Webhook['status'], Tone> = { PENDING: 'info', DELIVERED: 'ok', FAILED: 'bad', SKIPPED: 'muted' };
const WH_LABEL: Record<Webhook['status'], string> = { PENDING: 'Pendiente', DELIVERED: 'Entregado', FAILED: 'Fallido', SKIPPED: 'Omitido' };

/** ID corto (últimos 8 caracteres) con el completo en title. */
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

/**
 * Pagos en vivo: se refresca cada 2 s. Con `profile` solo muestra esa pasarela;
 * sin él, muestra todas.
 */
export function LivePayments({ profile }: { profile?: string }) {
  const client = useClient();
  const [tab, setTab] = useState<Tab>('payments');
  const [status, setStatus] = useState('');
  const payments = useAsync(() => client.payments(200), [client], LIVE_MS);
  const webhooks = useAsync(() => (tab === 'webhooks' ? client.webhooks(100) : Promise.resolve([] as Webhook[])), [client, tab], tab === 'webhooks' ? LIVE_MS : 0);
  const fraud = useAsync(() => (tab === 'fraud' ? client.fraud(50) : Promise.resolve([])), [client, tab], tab === 'fraud' ? LIVE_MS : 0);

  const mine = (payments.data ?? []).filter((p: Payment) => !profile || p.profile === profile);
  const counts = Object.fromEntries(PAYMENT_STATUSES.map((s) => [s, mine.filter((p) => p.status === s).length])) as Record<PaymentStatus, number>;
  const shown = mine.filter((p) => !status || p.status === status).slice(0, 50);
  const whs = (webhooks.data ?? []).filter((w) => !profile || w.profile === profile).slice(0, 50);
  const tabs = (Object.keys(TAB_LABEL) as Tab[]).filter((t) => t !== 'fraud' || !profile);

  return (
    <Card title={profile ? 'Pagos de esta pasarela' : 'Pagos de todas las pasarelas'} actions={<span className="muted small live"><span className="live-dot" aria-hidden="true" /> En vivo · cada 2 s</span>}>
      <div className="counts" aria-label="Pagos por estado">
        <button type="button" className={`count${status === '' ? ' is-on' : ''}`} onClick={() => setStatus('')}>
          <strong>{formatNumber(mine.length)}</strong><span>Todos</span>
        </button>
        {PAYMENT_STATUSES.filter((s) => counts[s] > 0).map((s) => (
          <button key={s} type="button" className={`count${status === s ? ' is-on' : ''}`} onClick={() => setStatus(s)} aria-label={`${PAYMENT_LABEL[s]}: ${counts[s]}`}>
            <strong>{formatNumber(counts[s])}</strong><span>{PAYMENT_LABEL[s]}</span>
          </button>
        ))}
      </div>

      <div role="tablist" aria-label="Tablas" className="tabs">
        {tabs.map((t) => (
          <button key={t} type="button" role="tab" aria-selected={tab === t} className={`tab${tab === t ? ' active' : ''}`} onClick={() => setTab(t)}>{TAB_LABEL[t]}</button>
        ))}
      </div>

      {tab === 'payments' && (
        <>
          <Loading error={payments.error} loading={payments.loading && !payments.data} onRetry={payments.reload} />
          {payments.data && shown.length === 0 && <p className="muted">Todavía no hay pagos{status ? ' en este estado' : ''}. Lanza un escenario para verlos aquí.</p>}
          {shown.length > 0 && (
            <Table caption="Pagos" head={['Hora', 'ID', 'Comercio', 'Referencia', 'Importe', 'Estado', 'Tarjeta', '3DS', 'Código']}>
              {shown.map((p) => (
                <tr key={p.id}>
                  <td>{formatDate(p.created_at)}</td><td><Id v={p.id} /></td><td>{p.merchant}</td><td><span className="ref" title={p.reference}>{p.reference}</span></td>
                  <td className="num">{formatMoney(p.amount, p.currency)}</td>
                  <td><Badge tone={PAY_TONE[p.status] ?? 'muted'}>{PAYMENT_LABEL[p.status] ?? p.status}</Badge></td>
                  <td>{p.brand ? `${p.brand} ${p.bin}...${p.last4}` : '-'}</td><td>{p.three_ds}</td><td>{p.response_code}</td>
                </tr>
              ))}
            </Table>
          )}
        </>
      )}

      {tab === 'webhooks' && (
        <>
          <Loading error={webhooks.error} loading={webhooks.loading && !webhooks.data} onRetry={webhooks.reload} />
          {webhooks.data && whs.length === 0 && <p className="muted">Sin webhooks todavía.</p>}
          {whs.length > 0 && (
            <Table caption="Webhooks" head={['Hora', 'Tipo', 'Pasarela', 'Estado', 'Intentos', 'HTTP']}>
              {whs.map((w) => (
                <tr key={w.id}>
                  <td>{formatDate(w.created_at)}</td><td>{w.type}</td><td>{w.profile}</td>
                  <td><Badge tone={WH_TONE[w.status] ?? 'muted'}>{WH_LABEL[w.status] ?? w.status}</Badge></td>
                  <td>{w.attempts}</td><td>{w.last_http || '-'}</td>
                </tr>
              ))}
            </Table>
          )}
        </>
      )}

      {tab === 'fraud' && (
        <>
          <Loading error={fraud.error} loading={fraud.loading && !fraud.data} onRetry={fraud.reload} />
          {fraud.data && fraud.data.length === 0 && <p className="muted">Sin bloqueos de fraude.</p>}
          {fraud.data && fraud.data.length > 0 && (
            <Table caption="Bloqueos de fraude" head={['Hora', 'Sesión', 'IP origen', 'Regla', 'Acción']}>
              {fraud.data.map((f) => (
                <tr key={f.id}>
                  <td>{formatDate(f.created_at)}</td><td><Id v={f.session_id} /></td><td>{f.src_ip}</td><td>{f.rule}</td><td>{f.action}</td>
                </tr>
              ))}
            </Table>
          )}
        </>
      )}
    </Card>
  );
}
