import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';
import App from './App';
import { TOKEN_KEY } from './api/client';
import { DataTable, LogView } from './components/ui';

const res = (status: number, body: unknown) => new Response(JSON.stringify(body), { status });

describe('entrada automatica por fragmento', () => {
  const platform = { stack: { services: [] }, cloud: { provider: 'none', compute: null, region: '', state: 'down', last_error: null, started_at: null }, profiles: [] };
  it('toma #token=..., lo guarda, limpia la URL y entra sin pedirlo', async () => {
    sessionStorage.clear();
    window.history.replaceState(null, '', '/#token=lab_abcdefghijklmnop1234');
    const fetchImpl = (async () => res(200, platform)) as unknown as typeof fetch;
    render(<App fetchImpl={fetchImpl} />);
    expect(await screen.findByRole('heading', { name: 'Plataforma' })).toBeInTheDocument();
    expect(sessionStorage.getItem(TOKEN_KEY)).toBe('lab_abcdefghijklmnop1234');
    expect(window.location.hash).toBe('');
  });
  it('ignora un fragmento con formato no valido', () => {
    sessionStorage.clear();
    window.history.replaceState(null, '', '/#token=<script>x');
    render(<App fetchImpl={(async () => res(200, platform)) as unknown as typeof fetch} />);
    expect(sessionStorage.getItem(TOKEN_KEY)).toBeNull();
    expect(screen.getByLabelText(/Token de control/)).toBeInTheDocument();
    window.history.replaceState(null, '', '/');
  });
});

describe('login y 401', () => {
  it('guarda el token en sessionStorage tras validarlo', async () => {
    const fetchImpl = (async () => res(200, { stack: { services: [] }, cloud: { provider: 'none', compute: null, region: '', state: 'down', last_error: null, started_at: null }, profiles: [] })) as unknown as typeof fetch;
    const u = userEvent.setup();
    render(<App fetchImpl={fetchImpl} />);
    await u.type(screen.getByLabelText(/Token de control/), 'secreto');
    await u.click(screen.getByRole('button', { name: 'Entrar' }));
    await waitFor(() => expect(sessionStorage.getItem(TOKEN_KEY)).toBe('secreto'));
    expect(await screen.findByRole('heading', { name: 'Plataforma' })).toBeInTheDocument();
  });

  it('token incorrecto muestra error y no lo guarda', async () => {
    const fetchImpl = (async () => res(401, { error: { code: 'unauthorized', message: 'no' } })) as unknown as typeof fetch;
    const u = userEvent.setup();
    render(<App fetchImpl={fetchImpl} />);
    await u.type(screen.getByLabelText(/Token de control/), 'malo');
    await u.click(screen.getByRole('button', { name: 'Entrar' }));
    expect(await screen.findByText('Token incorrecto.')).toBeInTheDocument();
    expect(sessionStorage.getItem(TOKEN_KEY)).toBeNull();
  });

  it('un 401 con sesion activa vuelve al login', async () => {
    sessionStorage.setItem(TOKEN_KEY, 'viejo');
    const fetchImpl = (async () => res(401, { error: { code: 'unauthorized', message: 'expirado' } })) as unknown as typeof fetch;
    render(<App fetchImpl={fetchImpl} />);
    expect(await screen.findByLabelText(/Token de control/)).toBeInTheDocument();
    expect(sessionStorage.getItem(TOKEN_KEY)).toBeNull();
  });
});

describe('escape de texto no confiable', () => {
  it('logs y tablas no interpretan HTML', () => {
    const evil = '<script>alert(1)</script><b>x</b>';
    const { container } = render(
      <>
        <LogView lines={[evil]} label="log" />
        <DataTable rows={[{ campo: evil }]} caption="t" />
      </>,
    );
    expect(container.querySelector('script')).toBeNull();
    expect(container.querySelector('b')).toBeNull();
    expect(screen.getAllByText(evil, { exact: false }).length).toBe(2);
  });
});
