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

const ICONS: Record<string, string> = {
  platform: 'M3 13h8V3H3v10zm0 8h8v-6H3v6zm10 0h8V11h-8v10zm0-18v6h8V3h-8z',
  payments: 'M3 6a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2v2H3V6zm0 4h18v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-8zm3 4v2h5v-2H6z',
  access: 'M12 2a5 5 0 0 0-5 5v3H6a2 2 0 0 0-2 2v8a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-8a2 2 0 0 0-2-2h-1V7a5 5 0 0 0-5-5zm-3 8V7a3 3 0 1 1 6 0v3H9z',
  audit: 'M12 2 4 5v6c0 5 3.4 9.7 8 11 4.6-1.3 8-6 8-11V5l-8-3zm-1 14-4-4 1.4-1.4L11 13.2l5.6-5.6L18 9l-7 7z',
};
function NavIcon({ id }: { id: string }) {
  return <svg width="18" height="18" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d={ICONS[id] ?? ''} /></svg>;
}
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
          <div className="brand"><svg width="28" height="28" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M12 2 4 5v6c0 5 3.4 9.7 8 11 4.6-1.3 8-6 8-11V5l-8-3zm0 4.2 4.5 1.7v3.6c0 3-1.8 5.9-4.5 7.1-2.7-1.2-4.5-4.1-4.5-7.1V7.9L12 6.2z" /></svg><span>PayLab<small>Laboratorio de pagos</small></span></div>
          <nav aria-label="Principal">
            <ul>
              {ROUTES.map((r) => (
                <li key={r.id}>
                  <a href={`#/${r.id}`} aria-current={route === r.id ? 'page' : undefined}><NavIcon id={r.id} />{r.label}</a>
                </li>
              ))}
            </ul>
          </nav>
          <div className="side-foot">
            {mock && <span className="badge badge-warn">Datos de demostracion</span>}
            {!mock && getToken() !== null && <button type="button" className="btn btn-sm" onClick={logout}>Cerrar sesion</button>}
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
