// Tipos del contrato control-v1 (docs/contracts/control-v1.md).
export type ServiceState = 'running' | 'exited' | 'restarting' | 'absent';
export type ServiceHealth = 'healthy' | 'unhealthy' | 'none';
export interface ServiceInfo {
  name: string;
  state: ServiceState;
  health: ServiceHealth;
  uptime_s: number;
  mem_mb: number;
}
export type CloudProvider = 'none' | 'aws' | 'azure';
export type CloudCompute = 'ecs' | 'eks' | 'container_apps' | 'aks';
export type CloudState = 'down' | 'starting' | 'applying' | 'up' | 'destroying' | 'error';
export interface CloudInfo {
  provider: CloudProvider;
  compute: CloudCompute | '' | null;
  region: string;
  state: CloudState;
  last_error: string | null;
  started_at: string | null;
}
export type ProfileStatus = 'ready' | 'experimental' | 'planned';
export interface ProviderProfile {
  name: string;
  status: ProfileStatus;
}
export interface Platform {
  stack: { services: ServiceInfo[] };
  cloud: CloudInfo;
  profiles: ProviderProfile[];
}
export type ServiceAction = 'start' | 'stop' | 'restart';
export interface CloudRequest {
  provider: 'aws' | 'azure';
  compute: CloudCompute;
  region: string;
  action: 'apply' | 'destroy';
}
export interface JobStarted {
  job_id: string;
}
export type JobKind = 'cloud_apply' | 'cloud_destroy' | 'scenario';
export type JobState = 'running' | 'ok' | 'error';
export interface Job {
  id: string;
  kind: JobKind;
  state: JobState;
  log_tail: string[];
  started_at: string | null;
  finished_at: string | null;
  /** Solo en jobs de escenario terminados. */
  result?: ScenarioResult;
}
export interface CloudResource {
  type: string;
  name: string;
  id: string;
}
export interface CloudResources {
  provider: string;
  resources: CloudResource[];
}
export interface Scenario {
  name: string;
  description: string;
  payments: number;
}
export type PaymentStatus =
  | 'CREATED' | 'PENDING_AUTH' | 'THREEDS_REQUIRED' | 'APPROVED' | 'DECLINED' | 'EXPIRED' | 'CANCELLED' | 'ERROR';
export interface Payment {
  id: string;
  merchant: string;
  profile: string;
  reference: string;
  /** Unidades menores (23333 COP = 233,33). */
  amount: number;
  currency: string;
  status: PaymentStatus;
  created_at: string;
  brand: string;
  bin: string;
  last4: string;
  three_ds: string;
  response_code: string;
}
export type WebhookStatus = 'PENDING' | 'DELIVERED' | 'FAILED' | 'SKIPPED';
export interface Webhook {
  id: string;
  type: string;
  session_id: string;
  profile: string;
  status: WebhookStatus;
  attempts: number;
  last_http: number;
  created_at: string;
}
export interface FraudBlock {
  id: number;
  session_id: string;
  src_ip: string;
  rule: string;
  action: string;
  created_at: string;
}
export interface ScenarioResult {
  scenario: string;
  type: string;
  merchant: string;
  by_status: Record<string, number>;
  webhooks: { checked: boolean; expected: number; received: number; missing: number };
  latency_ms: { p50: number; p95: number; max: number };
  requested: number;
  completed: number;
  errors: number;
  rate_limited: number;
  expectation_mismatches: number;
  three_ds: { expected: number; seen: number };
  duration_ms: number;
  payments_per_sec: number;
  load?: {
    arrival: 'constant' | 'poisson';
    target_tpm: number;
    achieved_tpm: number;
    max_schedule_lag_ms: number;
    saturated: boolean;
    concurrency: number;
  };
}
export interface Limits {
  api_per_min: number;
  checkout_per_min: number;
  api_per_min_default: number;
  checkout_per_min_default: number;
  overridden: boolean;
}
export interface RunTarget {
  profile: string;
  merchant: '1' | '2';
}
export interface LoadOptions {
  tpm: number;
  duration_seconds: number;
  arrival: 'constant' | 'poisson';
}
export interface Stats {
  sessions_by_status: Partial<Record<PaymentStatus, number>>;
  approval_rate: number | null;
  webhooks: { delivered: number; pending: number; failed: number };
  fraud_blocks: number;
  volume_by_currency: Record<string, number>;
}
export interface AccessMerchant {
  name: string;
  profile: string;
  api_key: string;
}
export interface Access {
  edge_url: string;
  control_url: string;
  log_files: string[];
  events: string[];
  merchants: AccessMerchant[];
}
export type Severity = 'critical' | 'high' | 'medium' | 'low' | 'info';
export type FindingStatus = 'open' | 'fixed' | 'verified';
export interface Finding {
  id: string;
  title: string;
  severity: Severity;
  control: string;
  tool: string;
  status: FindingStatus;
  evidence: string;
  created_at: string;
  updated_at: string;
  fixed_at: string | null;
  verified_at: string | null;
}
export type FindingInput = Pick<Finding, 'title' | 'severity' | 'control' | 'tool' | 'status' | 'evidence'>;
export interface FindingsSummary {
  total?: number;
  by_status: Partial<Record<FindingStatus, number>>;
  by_severity: Partial<Record<Severity, number>>;
}
