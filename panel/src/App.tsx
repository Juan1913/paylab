import { lazy, Suspense, useCallback, useEffect, useMemo, useState } from 'react';
import { ApiError, createClient } from './api/client';
import { ClientContext } from './api/context';
import { clearToken, consumeHashToken, getToken, isMockMode, setToken } from './lib/session';
import LoginPage from './pages/LoginPage';

const PlatformPage = lazy(() => import('./pages/PlatformPage'));
const PaymentsPage = lazy(() => import('./pages/PaymentsPage'));
const AccessPage = lazy(() => import('./pages/AccessPage'));
const AuditPage = lazy(() => import('./pages/AuditPage'));

const ROUTES = [
  { id: 'platform', label: 'Plataforma' },
  { id: 'payments', label: 'Pagos' },
  { id: 'access', label: 'Accesos' },
  { id: 'audit', label: 'Auditoria' },
] as const;
type RouteId = (typeof ROUTES)[number]['id'];

function readRoute(): RouteId {
  const h = window.location.hash.replace(/^#\/?/, '');
  return ROUTES.find((r) => r.id === h)?.id ?? 'platform';
}

export default function App({ fetchImpl }: { fetchImpl?: typeof fetch }) {
  const mock = isMockMode();
  const [authed, setAuthed] = useState(() => { consumeHashToken(); return mock || getToken() !== null; });
  // Modo abierto: si el proxy del panel inyecta el token (acceso local), la API responde sin pedir nada.
  const [probing, setProbing] = useState(() => !(mock || getToken() !== null));
  useEffect(() => {
    if (!probing) return;
    let alive = true;
    (async () => {
      try {
        const r = await (fetchImpl ?? fetch)('/api/platform', { headers: { Accept: 'application/json' }, cache: 'no-store' });
        if (alive && r.ok) setAuthed(true);
      } catch { /* sin servicio: se muestra el login */ }
      if (alive) setProbing(false);
    })();
    return () => { alive = false; };
  }, [probing, fetchImpl]);
  const [expired, setExpired] = useState(false);
  const [route, setRoute] = useState<RouteId>(readRoute);

  useEffect(() => {
    const on = () => setRoute(readRoute());
    window.addEventListener('hashchange', on);
    return () => window.removeEventListener('hashchange', on);
  }, []);

  const onUnauthorized = useCallback(() => {
    clearToken();
    setExpired(true);
    setAuthed(false);
  }, []);

  const client = useMemo(
    () => createClient({ fetchImpl, getToken, onUnauthorized }),
    [fetchImpl, onUnauthorized],
  );

  const login = async (token: string): Promise<string | null> => {
    setToken(token);
    try {
      await client.platform(); // valida el token (la API devuelve 401 si es incorrecto)
      setExpired(false);
      setAuthed(true);
      return null;
    } catch (e) {
      clearToken();
      if (e instanceof ApiError && e.status === 401) return 'Token incorrecto.';
      return e instanceof Error ? e.message : 'Error al conectar';
    }
  };

  if (!authed && probing) return <p className="muted" role="status">Conectando...</p>;
  if (!authed) return <LoginPage onLogin={login} expired={expired} />;

  const logout = () => { clearToken(); setExpired(false); setAuthed(false); };
  return (
    <ClientContext.Provider value={client}>
      <a className="skip" href="#main">Saltar al contenido</a>
      <div className="shell">
        <aside className="side">
          <div className="brand">PayLab</div>
          <nav aria-label="Principal">
            <ul>
              {ROUTES.map((r) => (
                <li key={r.id}>
                  <a href={`#/${r.id}`} aria-current={route === r.id ? 'page' : undefined}>{r.label}</a>
                </li>
              ))}
            </ul>
          </nav>
          <div className="side-foot">
            {mock && <span className="badge badge-warn">Datos de demostracion</span>}
            {!mock && <button type="button" className="btn btn-sm" onClick={logout}>Cerrar sesion</button>}
          </div>
        </aside>
        <main id="main" className="main" tabIndex={-1}>
          <Suspense fallback={<p className="muted" role="status">Cargando...</p>}>
            {route === 'platform' && <PlatformPage />}
            {route === 'payments' && <PaymentsPage />}
            {route === 'access' && <AccessPage />}
            {route === 'audit' && <AuditPage />}
          </Suspense>
        </main>
      </div>
    </ClientContext.Provider>
  );
}
