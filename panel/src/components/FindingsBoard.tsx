import { useId, useMemo, useState } from 'react';
import type { Finding, FindingInput, FindingStatus, Severity } from '../api/types';
import { SEVERITIES, SEVERITY_LABEL, STATUSES, STATUS_LABEL, filterFindings, summarizeFindings, type FindingFilters } from '../lib/findings';
import { formatDate } from '../lib/format';
import { Alert, Badge, ConfirmDialog, Field, type Tone } from './ui';

const SEV_TONE: Record<Severity, Tone> = { critical: 'bad', high: 'bad', medium: 'warn', low: 'info', info: 'muted' };
const ST_TONE: Record<FindingStatus, Tone> = { open: 'bad', fixed: 'warn', verified: 'ok' };
const KNOWN_TOOLS = ['nessus', 'zap', 'trivy', 'prowler', 'wazuh', 'manual'];
const EMPTY: FindingInput = { title: '', severity: 'medium', control: '', tool: 'manual', status: 'open', evidence: '' };

export interface FindingsBoardProps {
  findings: Finding[];
  onCreate: (f: FindingInput) => Promise<void>;
  onUpdate: (id: string, f: Partial<FindingInput>) => Promise<void>;
  onDelete: (id: string) => Promise<void>;
}

function FindingForm({ initial, submitLabel, onSubmit, onCancel }: {
  initial: FindingInput; submitLabel: string; onSubmit: (f: FindingInput) => Promise<void>; onCancel: () => void;
}) {
  const [f, setF] = useState<FindingInput>(initial);
  const [err, setErr] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const dl = useId();
  const set = <K extends keyof FindingInput>(k: K, v: FindingInput[K]) => setF((p) => ({ ...p, [k]: v }));

  const submit = async (e: React.SyntheticEvent) => {
    e.preventDefault();
    if (!f.title.trim()) { setErr('El titulo es obligatorio.'); return; }
    setBusy(true); setErr(null);
    try { await onSubmit({ ...f, title: f.title.trim(), control: f.control.trim(), tool: f.tool.trim() || 'manual' }); }
    catch (x) { setErr(x instanceof Error ? x.message : 'Error al guardar'); }
    finally { setBusy(false); }
  };

  return (
    <form className="finding-form" onSubmit={(e) => void submit(e)} aria-label={submitLabel}>
      <Field label="Titulo">{(id) => <input id={id} value={f.title} onChange={(e) => set('title', e.target.value)} maxLength={200} required />}</Field>
      <div className="form-grid">
        <Field label="Severidad">
          {(id) => (
            <select id={id} value={f.severity} onChange={(e) => set('severity', e.target.value as Severity)}>
              {SEVERITIES.map((s) => <option key={s} value={s}>{SEVERITY_LABEL[s]}</option>)}
            </select>
          )}
        </Field>
        <Field label="Control PCI DSS">{(id) => <input id={id} value={f.control} placeholder="PCI DSS 6.4.1" onChange={(e) => set('control', e.target.value)} maxLength={80} />}</Field>
        <Field label="Herramienta">
          {(id) => (
            <>
              <input id={id} list={dl} value={f.tool} onChange={(e) => set('tool', e.target.value)} maxLength={40} />
              <datalist id={dl}>{KNOWN_TOOLS.map((t) => <option key={t} value={t} />)}</datalist>
            </>
          )}
        </Field>
        <Field label="Estado">
          {(id) => (
            <select id={id} value={f.status} onChange={(e) => set('status', e.target.value as FindingStatus)}>
              {STATUSES.map((s) => <option key={s} value={s}>{STATUS_LABEL[s]}</option>)}
            </select>
          )}
        </Field>
      </div>
      <Field label="Evidencia">{(id) => <textarea id={id} rows={4} value={f.evidence} onChange={(e) => set('evidence', e.target.value)} maxLength={8000} />}</Field>
      {err && <Alert tone="bad">{err}</Alert>}
      <div className="row end">
        <button type="button" className="btn" onClick={onCancel}>Cancelar</button>
        <button type="submit" className="btn btn-primary" disabled={busy}>{submitLabel}</button>
      </div>
    </form>
  );
}

export function FindingsBoard({ findings, onCreate, onUpdate, onDelete }: FindingsBoardProps) {
  const [filters, setFilters] = useState<FindingFilters>({ severity: '', status: '', tool: '', text: '' });
  const [editing, setEditing] = useState<Finding | 'new' | null>(null);
  const [deleting, setDeleting] = useState<Finding | null>(null);
  const [error, setError] = useState<string | null>(null);
  const summary = useMemo(() => summarizeFindings(findings), [findings]);
  const shown = useMemo(() => filterFindings(findings, filters), [findings, filters]);
  const tools = useMemo(() => Array.from(new Set([...KNOWN_TOOLS, ...findings.map((f) => f.tool)])).sort(), [findings]);

  const guard = async (fn: () => Promise<void>) => {
    setError(null);
    try { await fn(); } catch (e) { setError(e instanceof Error ? e.message : 'Error'); }
  };

  return (
    <div className="stack">
      <div className="summary-grid" aria-label="Resumen de hallazgos">
        <div className="card">
          <h3>Por severidad</h3>
          <ul className="plain">
            {SEVERITIES.map((s) => <li key={s}><Badge tone={SEV_TONE[s]}>{SEVERITY_LABEL[s]}</Badge> <span data-testid={`sev-${s}`}>{summary.by_severity[s] ?? 0}</span></li>)}
          </ul>
        </div>
        <div className="card">
          <h3>Por estado</h3>
          <ul className="plain">
            {STATUSES.map((s) => <li key={s}><Badge tone={ST_TONE[s]}>{STATUS_LABEL[s]}</Badge> <span data-testid={`st-${s}`}>{summary.by_status[s] ?? 0}</span></li>)}
          </ul>
        </div>
      </div>

      <div className="card">
        <div className="card-head">
          <h2>Hallazgos</h2>
          <button type="button" className="btn btn-primary" onClick={() => setEditing('new')}>Nuevo hallazgo</button>
        </div>
        <div className="form-grid" role="search" aria-label="Filtros de hallazgos">
          <Field label="Buscar">{(id) => <input id={id} type="search" value={filters.text} onChange={(e) => setFilters({ ...filters, text: e.target.value })} />}</Field>
          <Field label="Filtrar severidad">
            {(id) => (
              <select id={id} value={filters.severity} onChange={(e) => setFilters({ ...filters, severity: e.target.value as Severity | '' })}>
                <option value="">Todas</option>{SEVERITIES.map((s) => <option key={s} value={s}>{SEVERITY_LABEL[s]}</option>)}
              </select>
            )}
          </Field>
          <Field label="Filtrar estado">
            {(id) => (
              <select id={id} value={filters.status} onChange={(e) => setFilters({ ...filters, status: e.target.value as FindingStatus | '' })}>
                <option value="">Todos</option>{STATUSES.map((s) => <option key={s} value={s}>{STATUS_LABEL[s]}</option>)}
              </select>
            )}
          </Field>
          <Field label="Filtrar herramienta">
            {(id) => (
              <select id={id} value={filters.tool} onChange={(e) => setFilters({ ...filters, tool: e.target.value })}>
                <option value="">Todas</option>{tools.map((t) => <option key={t} value={t}>{t}</option>)}
              </select>
            )}
          </Field>
        </div>
        {error && <Alert tone="bad">{error}</Alert>}

        {editing && (
          <FindingForm
            key={editing === 'new' ? 'new' : editing.id}
            initial={editing === 'new' ? EMPTY : { title: editing.title, severity: editing.severity, control: editing.control, tool: editing.tool, status: editing.status, evidence: editing.evidence }}
            submitLabel={editing === 'new' ? 'Crear hallazgo' : 'Guardar cambios'}
            onCancel={() => setEditing(null)}
            onSubmit={async (f) => {
              if (editing === 'new') await onCreate(f); else await onUpdate(editing.id, f);
              setEditing(null);
            }}
          />
        )}

        {shown.length === 0 ? <p className="muted">No hay hallazgos que coincidan.</p> : (
          <ul className="findings">
            {shown.map((f) => (
              <li key={f.id} className="finding">
                <div className="row between">
                  <h3>{f.title}</h3>
                  <div className="row"><Badge tone={SEV_TONE[f.severity]}>{SEVERITY_LABEL[f.severity]}</Badge><Badge tone={ST_TONE[f.status]}>{STATUS_LABEL[f.status]}</Badge></div>
                </div>
                <p className="muted">{f.control || 'Sin control'} - {f.tool}</p>
                <p className="muted small">Creado {formatDate(f.created_at)} - Corregido {formatDate(f.fixed_at)} - Verificado {formatDate(f.verified_at)}</p>
                {f.evidence && <pre className="evidence" aria-label={`Evidencia de ${f.title}`}>{f.evidence}</pre>}
                <div className="row">
                  {f.status === 'open' && <button type="button" className="btn btn-sm" onClick={() => void guard(() => onUpdate(f.id, { status: 'fixed' }))}>Marcar corregido</button>}
                  {f.status === 'fixed' && <button type="button" className="btn btn-sm" onClick={() => void guard(() => onUpdate(f.id, { status: 'verified' }))}>Marcar verificado</button>}
                  {f.status !== 'open' && <button type="button" className="btn btn-sm" onClick={() => void guard(() => onUpdate(f.id, { status: 'open' }))}>Reabrir</button>}
                  <button type="button" className="btn btn-sm" aria-label={`Editar ${f.title}`} onClick={() => setEditing(f)}>Editar</button>
                  <button type="button" className="btn btn-sm btn-danger" aria-label={`Borrar ${f.title}`} onClick={() => setDeleting(f)}>Borrar</button>
                </div>
              </li>
            ))}
          </ul>
        )}
      </div>

      {deleting && (
        <ConfirmDialog
          title="Borrar hallazgo" message={`Se borrara "${deleting.title}". No se puede deshacer.`} confirmLabel="Borrar" danger
          onCancel={() => setDeleting(null)}
          onConfirm={() => { const d = deleting; setDeleting(null); void guard(() => onDelete(d.id)); }}
        />
      )}
    </div>
  );
}
