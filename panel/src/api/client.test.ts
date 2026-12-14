import { describe, expect, it, vi } from 'vitest';
import { ApiError, createClient } from './client';

const jsonRes = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });

describe('cliente API', () => {
  it('envia Bearer y ruta relativa /api', async () => {
    const f = vi.fn(async () => jsonRes(200, { ok: true }));
    const c = createClient({ fetchImpl: f as unknown as typeof fetch, getToken: () => 'tok', onUnauthorized: vi.fn() });
    await c.health();
    const [url, init] = f.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe('/api/health');
    expect((init.headers as Record<string, string>)['Authorization']).toBe('Bearer tok');
  });

  it('401 invoca onUnauthorized y lanza ApiError', async () => {
    const onUnauthorized = vi.fn();
    const f = vi.fn(async () => jsonRes(401, { error: { code: 'unauthorized', message: 'token invalido' } }));
    const c = createClient({ fetchImpl: f as unknown as typeof fetch, getToken: () => 'x', onUnauthorized });
    await expect(c.platform()).rejects.toMatchObject({ status: 401, code: 'unauthorized', message: 'token invalido' });
    expect(onUnauthorized).toHaveBeenCalledOnce();
  });

  it('403 se propaga con el mensaje del servidor sin cerrar sesion', async () => {
    const onUnauthorized = vi.fn();
    const f = vi.fn(async () => jsonRes(403, { error: { code: 'protected', message: 'servicio protegido' } }));
    const c = createClient({ fetchImpl: f as unknown as typeof fetch, getToken: () => 'x', onUnauthorized });
    const err = await c.serviceAction('vault', 'stop').catch((e: unknown) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect((err as ApiError).status).toBe(403);
    expect(onUnauthorized).not.toHaveBeenCalled();
  });

  it('error de red y cuerpo no JSON', async () => {
    const c1 = createClient({ fetchImpl: (async () => { throw new TypeError('x'); }) as unknown as typeof fetch, getToken: () => null, onUnauthorized: vi.fn() });
    await expect(c1.health()).rejects.toMatchObject({ status: 0, code: 'network' });
    const c2 = createClient({ fetchImpl: (async () => new Response('<html>', { status: 502 })) as unknown as typeof fetch, getToken: () => null, onUnauthorized: vi.fn() });
    await expect(c2.health()).rejects.toMatchObject({ status: 502 });
  });

  it('codifica query y segmentos', async () => {
    const f = vi.fn(async () => jsonRes(200, []));
    const c = createClient({ fetchImpl: f as unknown as typeof fetch, getToken: () => 't', onUnauthorized: vi.fn() });
    await c.payments(50, 'APPROVED');
    await c.job('a/b');
    expect((f.mock.calls[0] as unknown as [string])[0]).toBe('/api/payments?limit=50&status=APPROVED');
    expect((f.mock.calls[1] as unknown as [string])[0]).toBe('/api/jobs/a%2Fb');
  });
});
