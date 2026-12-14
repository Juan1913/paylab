// Mock de la API dentro del frontend (?mock=1 / VITE_MOCK=1). Todo dato es falso.
import type {
  Access, CloudCompute, CloudInfo, CloudResource, Finding, FraudBlock, Job, Payment, PaymentStatus, Platform, ScenarioResult, ServiceInfo, Webhook,
} from './types';

interface MockJob { job: Job; t0: number; durationMs: number; steps: string[]; result?: ScenarioResult }

const now = () => new Date().toISOString();
const ago = (days: number) => new Date(Date.now() - days * 86400000).toISOString();
const PROTECTED = new Set(['core', 'db', 'edge', 'control', 'dockerproxy', 'panelproxy']);

export function createMockFetch(): typeof fetch {
  const services: ServiceInfo[] = [
    ['acquirer', 'running', 'healthy', 3600, 40], ['control', 'running', 'healthy', 86400, 31], ['core', 'running', 'none', 86000, 412],
    ['db', 'running', 'healthy', 86400, 230], ['dockerproxy', 'running', 'none', 86400, 12], ['edge', 'running', 'none', 86400, 48],
    ['localstack-aws', 'absent', 'none', 0, 0], ['localstack-azure', 'absent', 'none', 0, 0],
    ['merchantsim', 'running', 'healthy', 3600, 74], ['panelproxy', 'running', 'none', 86400, 9],
  ].map(([name, state, health, uptime_s, mem_mb]) => ({ name, state, health, uptime_s, mem_mb }) as ServiceInfo);
  let cloud: CloudInfo = { provider: 'none', compute: null, region: 'us-east-1', state: 'down', last_error: null, started_at: null };
  let resources: CloudResource[] = [];
  const jobs = new Map<string, MockJob>();
  let seq = 1;
  const findings: Finding[] = [
    { id: 'f1', title: 'Cabecera HSTS ausente en edge', severity: 'medium', control: 'PCI DSS 4.2.1', tool: 'zap', status: 'fixed', evidence: 'ZAP alerta 10035 en http://localhost:8080/\n<script>alert("no se ejecuta")</script>', created_at: ago(9), updated_at: ago(3), fixed_at: ago(3), verified_at: null },
    { id: 'f2', title: 'Imagen base con CVE alto', severity: 'high', control: 'PCI DSS 6.3.3', tool: 'trivy', status: 'open', evidence: 'trivy image paylab/core: CVE-2025-0000 (falso)', created_at: ago(5), updated_at: ago(5), fixed_at: null, verified_at: null },
    { id: 'f3', title: 'Politica de contrasenas debil en consola', severity: 'low', control: 'PCI DSS 8.3.6', tool: 'prowler', status: 'verified', evidence: 'Revalidado con prowler 5.x', created_at: ago(14), updated_at: ago(1), fixed_at: ago(6), verified_at: ago(1) },
    { id: 'f4', title: 'Rate limiting sin umbral en /sessions', severity: 'critical', control: 'PCI DSS 6.4.1', tool: 'manual', status: 'open', evidence: '500 peticiones/s sin 429 (entorno propio).', created_at: ago(2), updated_at: ago(2), fixed_at: null, verified_at: null },
  ];
  const statuses: PaymentStatus[] = ['APPROVED', 'DECLINED', 'THREEDS_REQUIRED', 'APPROVED', 'APPROVED', 'EXPIRED', 'CREATED', 'ERROR'];
  const payments: Payment[] = Array.from({ length: 40 }, (_, i) => ({
    id: `ses_mock${1000 + i}`, merchant: `Comercio demo ${(i % 2) + 1}`, profile: 'generic', reference: `SIM-mock-${i}`,
    amount: 10000 + i * 2333, currency: 'COP', status: statuses[i % statuses.length] ?? 'CREATED', created_at: ago(i / 24),
    brand: 'visa', bin: '424242', last4: '4242', three_ds: i % 8 === 2 ? 'challenge' : 'none', response_code: i % 8 === 1 ? '05' : '00',
  }));
  const webhooks: Webhook[] = Array.from({ length: 12 }, (_, i) => ({
    id: `evt_mock${i}`, type: i % 3 ? 'payment.approved' : 'payment.declined', session_id: `ses_mock${1000 + i}`, profile: 'generic',
    status: i % 6 === 5 ? 'FAILED' : 'DELIVERED', attempts: i % 6 === 5 ? 3 : 1, last_http: i % 6 === 5 ? 500 : 200, created_at: ago(i / 12),
  }));
  const fraud: FraudBlock[] = Array.from({ length: 8 }, (_, i) => ({
    id: 8 - i, session_id: `ses_mock${2000 + i}`, src_ip: '203.0.113.77', rule: 'card_testing_ip', action: 'block', created_at: ago(i / 6),
  }));
  const access: Access = {
    edge_url: 'http://localhost:8080', control_url: 'http://localhost:8090',
    log_files: ['./logs/core.json', './logs/edge-access.json'],
    events: ['auth_failed', 'rate_limited', 'fraud_rule_hit', 'session_created', 'payment_approved', 'payment_declined', 'webhook_delivered', 'webhook_failed'],
    merchants: [
      { name: 'Comercio demo 1', profile: 'generic', api_key: 'lab_sk_demo1_0000000000000000aaaa' },
      { name: 'Comercio demo 2', profile: 'generic', api_key: 'lab_sk_demo2_0000000000000000bbbb' },
    ],
  };
  const limits = { api_per_min: 600, checkout_per_min: 20, api_per_min_default: 600, checkout_per_min_default: 20, overridden: false };
  const scenarios = [
    { name: 'basico', description: 'Flujo feliz: pocos pagos aprobados con la tarjeta de prueba estandar.', payments: 5 },
    { name: 'card_testing', description: 'Patron de abuso "card testing" contra NUESTRO laboratorio.', payments: 200 },
    { name: 'carga', description: 'Carga sostenida contra el laboratorio.', payments: 1000 },
    { name: 'mezcla', description: 'Mezcla realista: aprobados, rechazos, vencida, emisor caido y 3DS.', payments: 60 },
  ];

  const startJob = (kind: Job['kind'], steps: string[], durationMs: number, result?: ScenarioResult, onEnd?: () => void): string => {
    const id = `job-${seq++}`;
    const job: Job = { id, kind, state: 'running', log_tail: [], started_at: now(), finished_at: null };
    jobs.set(id, { job, t0: Date.now(), durationMs, steps, result });
    if (onEnd) window.setTimeout(onEnd, durationMs);
    return id;
  };
  const view = (m: MockJob): Job => {
    const p = Math.min(1, (Date.now() - m.t0) / m.durationMs);
    const n = Math.max(1, Math.ceil(p * m.steps.length));
    const done = p >= 1;
    const out: Job = { ...m.job, log_tail: m.steps.slice(0, n), state: done ? 'ok' : 'running', finished_at: done ? now() : null };
    if (done && m.result !== undefined) out.result = m.result;
    return out;
  };

  const json = (status: number, body: unknown) =>
    new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
  const err = (status: number, code: string, message: string) => json(status, { error: { code, message } });

  return async (input, init) => {
    await new Promise((r) => window.setTimeout(r, 120));
    const url = new URL(typeof input === 'string' ? input : input instanceof URL ? input.href : input.url, window.location.origin);
    const method = (init?.method ?? 'GET').toUpperCase();
    const path = url.pathname.replace(/^\/api/, '');
    const body: Record<string, unknown> = typeof init?.body === 'string' ? (JSON.parse(init.body) as Record<string, unknown>) : {};
    let m: RegExpMatchArray | null;

    if (path === '/health') return json(200, { ok: true });
    if (path === '/platform') {
      const profiles = ['generic', 'placetopay', 'mercadopago', 'wompi', 'stripe', 'payu', 'paypal', 'transbank']
        .map((name, i) => ({ name, status: i === 0 ? 'ready' : 'experimental' }));
      return json(200, { stack: { services }, cloud, profiles } as Platform);
    }
    if ((m = path.match(/^\/platform\/services\/([^/]+)\/(start|stop|restart)$/)) && method === 'POST') {
      const [, name, action] = m;
      const svc = services.find((s) => s.name === name);
      if (!svc) return err(404, 'not_found', `Servicio desconocido: ${name}`);
      if (PROTECTED.has(svc.name) && action !== 'start') return err(403, 'protected_service', `El servicio ${svc.name} esta protegido y no se puede ${action === 'stop' ? 'detener' : 'reiniciar'} desde el panel.`);
      if (action === 'stop') Object.assign(svc, { state: 'exited', health: 'none', uptime_s: 0, mem_mb: 0 });
      else Object.assign(svc, { state: 'running', health: 'healthy', uptime_s: 2, mem_mb: 80 });
      return json(200, { ok: true });
    }
    if ((m = path.match(/^\/platform\/services\/([^/]+)\/logs$/))) {
      const name = decodeURIComponent(m[1] ?? '');
      const tail = Number(url.searchParams.get('tail') ?? 200);
      const lines = Array.from({ length: Math.min(tail, 30) }, (_, i) =>
        `{"ts":"${ago(i / 1440)}","level":"info","svc":"${name}","event":"${i % 7 === 0 ? 'rate_limited' : 'request'}","msg":"<img src=x onerror=alert(1)> peticion ${i}"}`);
      return json(200, { lines });
    }
    if (path === '/cloud' && method === 'POST') {
      const req = body as { provider: 'aws' | 'azure'; compute: CloudCompute; region: string; action: 'apply' | 'destroy' };
      if (req.action === 'apply') {
        if (cloud.provider !== 'none' && cloud.provider !== req.provider && cloud.state !== 'down') return err(409, 'cloud_busy', `Ya hay una nube activa (${cloud.provider}). Destruyela antes.`);
        cloud = { provider: req.provider, compute: req.compute, region: req.region, state: 'applying', last_error: null, started_at: now() };
        const id = startJob('cloud_apply', ['Arrancando emulador...', `tofu init (infra/${req.provider})`, 'tofu plan: 6 a crear', 'aws_kms_key.vault: creating', 'aws_s3_bucket.logs: creating', 'Apply complete! 6 added.'], 9000, undefined, () => {
          cloud = { ...cloud, state: 'up' };
          resources = [
            { type: `${req.provider}_kms_key`, name: 'vault', id: 'key-0001' }, { type: `${req.provider}_bucket`, name: 'logs', id: 'paylab-logs' },
            { type: `${req.provider}_${req.compute}`, name: 'core', id: 'svc-core' },
          ];
        });
        return json(202, { job_id: id });
      }
      cloud = { ...cloud, state: 'destroying' };
      const id = startJob('cloud_destroy', ['tofu destroy', 'Destroy complete! 6 destroyed.'], 5000, undefined, () => { cloud = { provider: 'none', compute: null, region: cloud.region, state: 'down', last_error: null, started_at: null }; resources = []; });
      return json(202, { job_id: id });
    }
    if ((m = path.match(/^\/jobs\/([^/]+)$/))) {
      const j = jobs.get(decodeURIComponent(m[1] ?? ''));
      return j ? json(200, view(j)) : err(404, 'not_found', 'Job no encontrado');
    }
    if (path === '/cloud/resources') return json(200, { provider: cloud.provider, resources });
    if (path === '/scenarios') return json(200, scenarios);
    if (path === '/scenarios/run' && method === 'POST') {
      const name = typeof body['name'] === 'string' ? body['name'] : 'yaml-propio';
      if (typeof body['yaml'] === 'string' && body['yaml'].trim() === '') return err(400, 'bad_request', 'YAML vacio');
      const result: ScenarioResult = { scenario: name, type: 'payments', merchant: '1', by_status: { APPROVED: 4, DECLINED: 1 }, webhooks: { checked: true, expected: 5, received: 5, missing: 0 }, latency_ms: { p50: 142, p95: 611, max: 700 }, requested: 5, completed: 5, errors: 0, rate_limited: 0, expectation_mismatches: 0, three_ds: { expected: 0, seen: 0 }, duration_ms: 5200, payments_per_sec: 1.0 };
      return json(202, { job_id: startJob('scenario', [`Escenario ${name}`, 'Sembrando comercios...', 'Lanzando pagos 10/40', 'Lanzando pagos 40/40', 'Esperando webhooks', 'Listo'], 7000, result) });
    }
    if (path === '/limits') {
      if (method === 'PATCH') {
        const a = body['api_per_min'], c = body['checkout_per_min'];
        const bad = (v: unknown) => v !== undefined && (typeof v !== 'number' || !Number.isInteger(v) || v < 1 || v > 1000000);
        if ((a === undefined && c === undefined) || bad(a) || bad(c)) return err(400, 'invalid_request', 'Limites entre 1 y 1000000 por minuto');
        if (typeof a === 'number') limits.api_per_min = a;
        if (typeof c === 'number') limits.checkout_per_min = c;
      }
      if (method === 'DELETE') { limits.api_per_min = limits.api_per_min_default; limits.checkout_per_min = limits.checkout_per_min_default; }
      limits.overridden = limits.api_per_min !== limits.api_per_min_default || limits.checkout_per_min !== limits.checkout_per_min_default;
      return json(200, limits);
    }
    if (path === '/payments') {
      const st = url.searchParams.get('status');
      const limit = Number(url.searchParams.get('limit') ?? 50);
      return json(200, payments.filter((p) => !st || p.status === st).slice(0, limit));
    }
    if (path === '/webhooks') return json(200, webhooks);
    if (path === '/fraud') return json(200, fraud);
    if (path === '/stats') {
      const by: Record<string, number> = {};
      payments.forEach((p) => { by[p.status] = (by[p.status] ?? 0) + 1; });
      return json(200, { sessions_by_status: by, approval_rate: 0.8, webhooks: { delivered: 10, pending: 1, failed: 1 }, fraud_blocks: fraud.length, volume_by_currency: { COP: 963252400 } });
    }
    if (path === '/access') return json(200, access);
    if (path === '/findings' && method === 'GET') return json(200, findings);
    if (path === '/findings' && method === 'POST') {
      const f: Finding = { id: `f${seq++}`, title: '', severity: 'medium', control: '', tool: 'manual', status: 'open', evidence: '', ...(body as Partial<Finding>), created_at: now(), updated_at: now(), fixed_at: null, verified_at: null };
      if (!f.title.trim()) return err(400, 'bad_request', 'El titulo es obligatorio');
      findings.unshift(f);
      return json(201, f);
    }
    if ((m = path.match(/^\/findings\/([^/]+)$/))) {
      const idx = findings.findIndex((f) => f.id === decodeURIComponent(m?.[1] ?? ''));
      const cur = findings[idx];
      if (!cur) return err(404, 'not_found', 'Hallazgo no encontrado');
      if (method === 'DELETE') { findings.splice(idx, 1); return json(200, { ok: true }); }
      const patch = body as Partial<Finding>;
      const next: Finding = { ...cur, ...patch, updated_at: now() };
      if (next.status === 'fixed' && cur.status !== 'fixed') next.fixed_at = now();
      if (next.status === 'verified' && cur.status !== 'verified') { next.verified_at = now(); next.fixed_at = next.fixed_at ?? now(); }
      if (next.status === 'open') { next.fixed_at = null; next.verified_at = null; }
      findings[idx] = next;
      return json(200, next);
    }
    return err(404, 'not_found', `Ruta no encontrada: ${path}`);
  };
}
