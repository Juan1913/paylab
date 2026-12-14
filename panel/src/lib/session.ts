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
