import { describe, expect, it } from 'vitest';
import { formatMem, formatMoney, formatPercent, formatUptime, maskSecret, percentile } from './format';
import { scenarioResult } from './result';
import type { Job } from '../api/types';

describe('formateadores', () => {
  it('uptime', () => {
    expect(formatUptime(5)).toBe('5 s');
    expect(formatUptime(125)).toBe('2 min 5 s');
    expect(formatUptime(3700)).toBe('1 h 1 min');
    expect(formatUptime(90000)).toBe('1 d 1 h');
    expect(formatUptime(null)).toBe('-');
  });
  it('memoria y porcentaje', () => {
    expect(formatMem(210)).toBe('210 MB');
    expect(formatMem(2048)).toBe('2.0 GB');
    expect(formatPercent(0.82)).toBe('82.0 %');
    expect(formatPercent(undefined)).toBe('-');
  });
  it('maskSecret no revela el medio de la clave', () => {
    const k = 'lab_sk_abcdefghijklmnop1234';
    const m = maskSecret(k);
    expect(m).not.toContain('abcdefgh');
    expect(m.endsWith('1234')).toBe(true);
  });
  it('percentil', () => {
    expect(percentile([], 50)).toBeNull();
    expect(percentile([1, 2, 3, 4, 100], 50)).toBe(3);
    expect(percentile([1, 2, 3, 4, 100], 95)).toBe(100);
  });
  it('importes en unidades menores', () => {
    expect(formatMoney(23333, 'COP')).toBe('233,33 COP');
    expect(formatMoney(null, 'COP')).toBe('-');
  });
  it('resultado de escenario solo si el job termino ok', () => {
    const job = { id: 'j', kind: 'scenario', state: 'running', log_tail: [], started_at: null, finished_at: null } as Job;
    expect(scenarioResult(null)).toBeNull();
    expect(scenarioResult(job)).toBeNull();
  });
});
