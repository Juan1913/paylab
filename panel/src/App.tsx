import { lazy, Suspense, useCallback, useEffect, useMemo, useState } from 'react';
import { ApiError, createClient } from './api/client';
import { ClientContext, useClient } from './api/context';
import { clearToken, consumeHashToken, getToken, isMockMode, setToken } from './lib/session';
import { useAsync } from './lib/hooks';
import LoginPage from './pages/LoginPage';

const GatewaysPage = lazy(() => import('./pages/GatewaysPage'));
const GatewayPage = lazy(() => import('./pages/GatewayPage'));
const ExecutionPage = lazy(() => import('./pages/ExecutionPage'));
const PlatformPage = lazy(() => import('./pages/PlatformPage'));

/** Estado del laboratorio siempre visible en el menu (se refresca solo). */
function SideStatus() {
  const client = useClient();
  const plat = useAsync(() => client.platform(), [client], 5000);
  const list = plat.data?.stack.services ?? [];
  if (plat.error && !plat.data) return <div className="side-status"><span className="dot dot-bad" aria-hidden="true" /><strong>Sin conexión</strong><span className="muted">con el control</span></div>;
  if (list.length === 0) return null;
  const up = list.filter((s) => s.state === 'running').length;
  const starting = list.filter((s) => s.state === 'restarting' || s.health === 'starting').length;
  const bad = list.filter((s) => s.health === 'unhealthy').length;
  const tone = bad > 0 || up < list.length ? 'bad' : starting > 0 ? 'warn' : 'ok';
  const title = starting > 0 ? 'Iniciando servicios' : up === list.length && bad === 0 ? 'Laboratorio en marcha' : bad > 0 ? 'Servicios con fallos' : 'Servicios detenidos';
  return (
    <div className="side-status" role="status" aria-live="polite">
      <span className={`dot dot-${tone}`} aria-hidden="true" />
      <strong>{title}</strong>
      <span className="muted">{up} de {list.length} servicios activos</span>
    </div>
  );
}

// Menú principal. La pasarela abierta cuenta como «Pasarelas».
const NAV = [
  { id: 'gateways', label: 'Pasarelas' },
  { id: 'execution', label: 'Ejecución' },
  { id: 'platform', label: 'Servicios' },
] as const;

const ICONS: Record<string, string> = {
  gateways: 'M4 4h7v7H4V4zm9 0h7v7h-7V4zM4 13h7v7H4v-7zm9 0h7v7h-7v-7z',
  execution: 'M3 3h2v18H3V3zm4 12h3v6H7v-6zm5-6h3v12h-3V9zm5-4h3v16h-3V5z',
  platform: 'M3 13h8V3H3v10zm0 8h8v-6H3v6zm10 0h8V11h-8v10zm0-18v6h8V3h-8z',
};
function NavIcon({ id }: { id: string }) {
  return <svg width="18" height="18" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d={ICONS[id] ?? ''} /></svg>;
}

type Route = { view: 'gateways' } | { view: 'gateway'; name: string } | { view: 'execution' } | { view: 'platform' };

function readRoute(): Route {
  const h = window.location.hash.replace(/^#\/?/, '');
  const gw = /^gateway\/([A-Za-z0-9_-]{1,64})$/.exec(h);
  const name = gw?.[1];
  if (name) return { view: 'gateway', name };
  if (h === 'execution') return { view: 'execution' };
  if (h === 'platform') return { view: 'platform' };
  return { view: 'gateways' };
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
  const [route, setRoute] = useState<Route>(readRoute);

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
            <div className="nav-label" aria-hidden="true">Laboratorio</div>
            <ul>
              {NAV.map((r) => {
                const active = route.view === r.id || (route.view === 'gateway' && r.id === 'gateways');
                return (
                  <li key={r.id}>
                    <a href={`#/${r.id}`} aria-current={active ? 'page' : undefined}><NavIcon id={r.id} />{r.label}</a>
                  </li>
                );
              })}
            </ul>
          </nav>
          <div className="side-foot">
            <SideStatus />
            {mock && <span className="badge badge-warn">Datos de demostracion</span>}
            {!mock && getToken() !== null && <button type="button" className="btn btn-sm" onClick={logout}>Cerrar sesion</button>}
          </div>
        </aside>
        <main id="main" className="main" tabIndex={-1}>
          <Suspense fallback={<p className="muted" role="status">Cargando...</p>}>
            {route.view === 'gateways' && <GatewaysPage />}
            {route.view === 'gateway' && <GatewayPage key={route.name} name={route.name} />}
            {route.view === 'execution' && <ExecutionPage />}
            {route.view === 'platform' && <PlatformPage />}
          </Suspense>
        </main>
      </div>
    </ClientContext.Provider>
  );
}
