import { useClient } from '../api/context';
import { FindingsBoard } from '../components/FindingsBoard';
import { Loading } from '../components/ui';
import { useAsync } from '../lib/hooks';

export default function AuditPage() {
  const client = useClient();
  const list = useAsync(() => client.findings(), [client]);
  return (
    <div className="stack">
      <h1>Auditoria</h1>
      <p className="muted">Registra los hallazgos de tus herramientas contra este laboratorio y sigue su ciclo abierto, corregido, verificado.</p>
      <Loading error={list.error} loading={list.loading && !list.data} onRetry={list.reload} />
      {list.data && (
        <FindingsBoard
          findings={list.data}
          onCreate={async (f) => { await client.createFinding(f); list.reload(); }}
          onUpdate={async (id, f) => { await client.updateFinding(id, f); list.reload(); }}
          onDelete={async (id) => { await client.deleteFinding(id); list.reload(); }}
        />
      )}
    </div>
  );
}
