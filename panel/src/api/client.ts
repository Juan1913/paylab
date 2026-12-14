import type {
  Limits,
  LoadOptions,
  RunTarget,
  Access, CloudRequest, CloudResources, Finding, FindingInput, FindingsSummary, Job, JobStarted,
  Platform, Payment, FraudBlock, Webhook, Scenario, ServiceAction, Stats,
} from './types';

export const TOKEN_KEY = 'paylab.token';

export class ApiError extends Error {
  readonly status: number;
  readonly code: string;
  constructor(status: number, code: string, message: string) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.code = code;
  }
}

export interface ClientOptions {
  fetchImpl?: typeof fetch;
  getToken: () => string | null;
  onUnauthorized: () => void;
}

function isRecord(v: unknown): v is Record<string, unknown> {
  return typeof v === 'object' && v !== null;
}

/** Extrae {"error":{"code","message"}} o devuelve un error generico. */
export function parseErrorBody(status: number, body: unknown): ApiError {
  if (isRecord(body) && isRecord(body['error'])) {
    const e = body['error'];
    const code = typeof e['code'] === 'string' ? e['code'] : `http_${status}`;
    const message = typeof e['message'] === 'string' ? e['message'] : `Error HTTP ${status}`;
    return new ApiError(status, code, message);
  }
  return new ApiError(status, `http_${status}`, `Error HTTP ${status}`);
}

export function createClient(opts: ClientOptions) {
  const doFetch: typeof fetch = (...a) => (opts.fetchImpl ?? fetch)(...a);

  async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
    const headers: Record<string, string> = { Accept: 'application/json' };
    const token = opts.getToken();
    if (token) headers['Authorization'] = `Bearer ${token}`;
    const init: RequestInit = { method, headers, cache: 'no-store' };
    if (body !== undefined) {
      headers['Content-Type'] = 'application/json';
      init.body = JSON.stringify(body);
    }
    let res: Response;
    try {
      res = await doFetch(`/api${path}`, init);
    } catch {
      throw new ApiError(0, 'network', 'No se pudo contactar con el servicio de control.');
    }
    let data: unknown = null;
    const text = await res.text();
    if (text) {
      try {
        data = JSON.parse(text);
      } catch {
        data = null;
      }
    }
    if (res.status === 401) {
      opts.onUnauthorized();
      throw parseErrorBody(401, data);
    }
    if (!res.ok) throw parseErrorBody(res.status, data);
    return data as T;
  }

  const q = (params: Record<string, string | number | undefined>) => {
    const sp = new URLSearchParams();
    for (const [k, v] of Object.entries(params)) if (v !== undefined && v !== '') sp.set(k, String(v));
    const s = sp.toString();
    return s ? `?${s}` : '';
  };
  const seg = encodeURIComponent;

  return {
    request,
    health: () => request<{ ok: boolean }>('GET', '/health'),
    platform: () => request<Platform>('GET', '/platform'),
    serviceAction: (name: string, action: ServiceAction) =>
      request<unknown>('POST', `/platform/services/${seg(name)}/${action}`),
    serviceLogs: (name: string, tail = 200) =>
      request<{ lines: string[] }>('GET', `/platform/services/${seg(name)}/logs${q({ tail })}`),
    cloud: (req: CloudRequest) => request<JobStarted>('POST', '/cloud', req),
    cloudResources: () => request<CloudResources>('GET', '/cloud/resources'),
    job: (id: string) => request<Job>('GET', `/jobs/${seg(id)}`),
    scenarios: async () => (await request<Scenario[] | null>('GET', '/scenarios')) ?? [],
    runScenario: (b: ({ name: string } | { yaml: string }) & Partial<LoadOptions> & Partial<RunTarget>) => request<JobStarted>('POST', '/scenarios/run', b),
    payments: (limit = 50, status?: string) => request<Payment[]>('GET', `/payments${q({ limit, status })}`),
    webhooks: (limit = 50) => request<Webhook[]>('GET', `/webhooks${q({ limit })}`),
    fraud: (limit = 50) => request<FraudBlock[]>('GET', `/fraud${q({ limit })}`),
    stats: () => request<Stats>('GET', '/stats'),
    limits: () => request<Limits>('GET', '/limits'),
    setLimits: (l: Partial<Pick<Limits, 'api_per_min' | 'checkout_per_min'>>) => request<Limits>('PATCH', '/limits', l),
    resetLimits: () => request<Limits>('DELETE', '/limits'),
    access: () => request<Access>('GET', '/access'),
    findings: async () => (await request<Finding[] | null>('GET', '/findings')) ?? [],
    createFinding: (f: FindingInput) => request<Finding>('POST', '/findings', f),
    updateFinding: (id: string, f: Partial<FindingInput>) => request<Finding>('PATCH', `/findings/${seg(id)}`, f),
    deleteFinding: (id: string) => request<unknown>('DELETE', `/findings/${seg(id)}`),
    findingsSummary: () => request<FindingsSummary>('GET', '/findings/summary'),
  };
}

export type Client = ReturnType<typeof createClient>;
