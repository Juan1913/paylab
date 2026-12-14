import { useEffect, useId, useRef, useState, type ReactNode } from 'react';
import { formatCell } from '../lib/format';

export type Tone = 'ok' | 'warn' | 'bad' | 'info' | 'muted';

export function Badge({ tone = 'muted', children }: { tone?: Tone; children: ReactNode }) {
  return <span className={`badge badge-${tone}`}>{children}</span>;
}

export function Alert({ tone = 'info', title, children }: { tone?: 'info' | 'warn' | 'bad' | 'ok'; title?: string; children?: ReactNode }) {
  return (
    <div className={`alert alert-${tone}`} role={tone === 'bad' ? 'alert' : 'status'}>
      {title && <strong>{title} </strong>}
      {children}
    </div>
  );
}

export function Card({ title, actions, children }: { title: string; actions?: ReactNode; children: ReactNode }) {
  const id = useId();
  return (
    <section className="card" aria-labelledby={id}>
      <header className="card-head">
        <h2 id={id}>{title}</h2>
        {actions && <div className="row">{actions}</div>}
      </header>
      {children}
    </section>
  );
}

/** Los logs y la evidencia son datos no confiables: solo texto (React escapa). */
export function LogView({ lines, label }: { lines: string[]; label: string }) {
  const ref = useRef<HTMLPreElement>(null);
  useEffect(() => {
    const el = ref.current;
    if (el) el.scrollTop = el.scrollHeight;
  }, [lines]);
  return (
    <pre className="log" ref={ref} tabIndex={0} aria-label={label}>
      {lines.length ? lines.join('\n') : '(sin salida)'}
    </pre>
  );
}

export function ConfirmDialog(props: {
  title: string; message: ReactNode; confirmLabel: string; danger?: boolean;
  onConfirm: () => void; onCancel: () => void;
}) {
  const titleId = useId();
  const cancelRef = useRef<HTMLButtonElement>(null);
  useEffect(() => {
    const prev = document.activeElement as HTMLElement | null;
    cancelRef.current?.focus();
    return () => prev?.focus?.();
  }, []);
  return (
    <div className="overlay" onKeyDown={(e) => { if (e.key === 'Escape') props.onCancel(); }}>
      <div className="dialog" role="dialog" aria-modal="true" aria-labelledby={titleId}>
        <h2 id={titleId}>{props.title}</h2>
        <div>{props.message}</div>
        <div className="row end">
          <button type="button" ref={cancelRef} className="btn" onClick={props.onCancel}>Cancelar</button>
          <button type="button" className={`btn ${props.danger ? 'btn-danger' : 'btn-primary'}`} onClick={props.onConfirm}>
            {props.confirmLabel}
          </button>
        </div>
      </div>
    </div>
  );
}

export function CopyButton({ value, label }: { value: string; label: string }) {
  const [done, setDone] = useState(false);
  const [failed, setFailed] = useState(false);
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(value);
      setDone(true); setFailed(false);
      window.setTimeout(() => setDone(false), 1500);
    } catch {
      setFailed(true);
    }
  };
  return (
    <button type="button" className="btn btn-sm" onClick={() => void copy()} aria-label={label}>
      {done ? 'Copiado' : failed ? 'No se pudo copiar' : 'Copiar'}
    </button>
  );
}

export function Loading({ error, loading, onRetry }: { error: string | null; loading: boolean; onRetry?: () => void }) {
  if (error) {
    return (
      <Alert tone="bad" title="Error:">
        {error} {onRetry && <button type="button" className="btn btn-sm" onClick={onRetry}>Reintentar</button>}
      </Alert>
    );
  }
  return loading ? <p className="muted" role="status">Cargando...</p> : null;
}

export function DataTable({ rows, caption, empty = 'Sin datos.' }: { rows: Record<string, unknown>[]; caption: string; empty?: string }) {
  if (rows.length === 0) return <p className="muted">{empty}</p>;
  const cols = Array.from(new Set(rows.flatMap((r) => Object.keys(r))));
  return (
    <div className="table-wrap" tabIndex={0} role="region" aria-label={caption}>
      <table>
        <caption className="sr-only">{caption}</caption>
        <thead>
          <tr>{cols.map((c) => <th key={c} scope="col">{c}</th>)}</tr>
        </thead>
        <tbody>
          {rows.map((r, i) => (
            <tr key={i}>{cols.map((c) => <td key={c}>{formatCell(r[c])}</td>)}</tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

export function Field({ label, children }: { label: string; children: (id: string) => ReactNode }) {
  const id = useId();
  return (
    <div className="field">
      <label htmlFor={id}>{label}</label>
      {children(id)}
    </div>
  );
}

/** Barras horizontales en SVG propio. */
export function BarChart({ data, label }: { data: { label: string; value: number }[]; label: string }) {
  const max = Math.max(1, ...data.map((d) => d.value));
  const rowH = 24;
  return (
    <svg className="chart" role="img" aria-label={label} viewBox={`0 0 300 ${data.length * rowH}`} width="100%">
      {data.map((d, i) => (
        <g key={d.label} transform={`translate(0 ${i * rowH})`}>
          <text x="0" y="16" className="chart-text">{d.label}</text>
          <rect x="110" y="5" height="14" rx="2" width={Math.max(2, (d.value / max) * 150)} className="chart-bar" />
          <text x={115 + (d.value / max) * 150} y="16" className="chart-text">{d.value}</text>
        </g>
      ))}
    </svg>
  );
}
