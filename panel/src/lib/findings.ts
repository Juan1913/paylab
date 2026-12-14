import type { Finding, FindingStatus, FindingsSummary, Severity } from '../api/types';

export const SEVERITIES: Severity[] = ['critical', 'high', 'medium', 'low', 'info'];
export const STATUSES: FindingStatus[] = ['open', 'fixed', 'verified'];
export const SEVERITY_LABEL: Record<Severity, string> = {
  critical: 'Critica', high: 'Alta', medium: 'Media', low: 'Baja', info: 'Informativa',
};
export const STATUS_LABEL: Record<FindingStatus, string> = {
  open: 'Abierto', fixed: 'Corregido', verified: 'Verificado',
};

export function summarizeFindings(list: Finding[]): FindingsSummary {
  const by_status: FindingsSummary['by_status'] = {};
  const by_severity: FindingsSummary['by_severity'] = {};
  for (const f of list) {
    by_status[f.status] = (by_status[f.status] ?? 0) + 1;
    by_severity[f.severity] = (by_severity[f.severity] ?? 0) + 1;
  }
  return { by_status, by_severity };
}

export interface FindingFilters { severity: Severity | ''; status: FindingStatus | ''; tool: string; text: string }

export function filterFindings(list: Finding[], f: FindingFilters): Finding[] {
  const t = f.text.trim().toLowerCase();
  return list.filter(
    (x) =>
      (!f.severity || x.severity === f.severity) &&
      (!f.status || x.status === f.status) &&
      (!f.tool || x.tool === f.tool) &&
      (!t || x.title.toLowerCase().includes(t) || x.control.toLowerCase().includes(t)),
  );
}
