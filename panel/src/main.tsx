import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import App from './App';
import { isMockMode } from './lib/session';
import './styles.css';

async function boot() {
  const el = document.getElementById('root');
  if (!el) throw new Error('#root no encontrado');
  let fetchImpl: typeof fetch | undefined;
  if (isMockMode()) {
    const { createMockFetch } = await import('./api/mock');
    fetchImpl = createMockFetch();
  }
  createRoot(el).render(
    <StrictMode>
      <App fetchImpl={fetchImpl} />
    </StrictMode>,
  );
}
void boot();
