import { TOKEN_KEY } from '../api/client';

export const getToken = (): string | null => {
  try { return sessionStorage.getItem(TOKEN_KEY); } catch { return null; }
};
export const setToken = (t: string): void => sessionStorage.setItem(TOKEN_KEY, t);
export const clearToken = (): void => {
  try { sessionStorage.removeItem(TOKEN_KEY); } catch { /* sin almacenamiento */ }
};
export const isMockMode = (): boolean =>
  import.meta.env['VITE_MOCK'] === '1' || new URLSearchParams(window.location.search).get('mock') === '1';

/**
 * Entrada automatica: `paylab.sh up` abre el panel como `http://localhost:8090/#token=<token>`.
 * El fragmento no viaja al servidor (ni a logs ni a cabeceras Referer). Se lee una vez, se guarda en sessionStorage
 * y se borra de la barra de direcciones. Solo se acepta un formato de token razonable.
 */
export const consumeHashToken = (): void => {
  const m = /^#token=([A-Za-z0-9_-]{16,200})$/.exec(window.location.hash);
  if (!m?.[1]) return;
  setToken(m[1]);
  window.history.replaceState(null, '', window.location.pathname + window.location.search);
};
