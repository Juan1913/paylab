import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it, vi } from 'vitest';
import type { Finding } from '../api/types';
import { FindingsBoard } from './FindingsBoard';

const mk = (o: Partial<Finding>): Finding => ({
  id: 'x', title: 't', severity: 'low', control: 'PCI DSS 1.1', tool: 'zap', status: 'open', evidence: '',
  created_at: '2026-01-01T00:00:00Z', updated_at: '2026-01-01T00:00:00Z', fixed_at: null, verified_at: null, ...o,
});
const list = [
  mk({ id: '1', title: 'Alfa', severity: 'high', status: 'open' }),
  mk({ id: '2', title: 'Beta', severity: 'low', status: 'fixed', tool: 'trivy' }),
  mk({ id: '3', title: 'Gamma', severity: 'high', status: 'verified' }),
];
const noop = () => Promise.resolve();

describe('FindingsBoard', () => {
  it('resume por severidad y estado', () => {
    render(<FindingsBoard findings={list} onCreate={noop} onUpdate={noop} onDelete={noop} />);
    expect(screen.getByTestId('sev-high')).toHaveTextContent('2');
    expect(screen.getByTestId('st-fixed')).toHaveTextContent('1');
  });

  it('filtra por severidad', async () => {
    const u = userEvent.setup();
    render(<FindingsBoard findings={list} onCreate={noop} onUpdate={noop} onDelete={noop} />);
    await u.selectOptions(screen.getByLabelText('Filtrar severidad'), 'low');
    expect(screen.queryByText('Alfa')).not.toBeInTheDocument();
    expect(screen.getByText('Beta')).toBeInTheDocument();
  });

  it('crea un hallazgo y valida titulo', async () => {
    const u = userEvent.setup();
    const onCreate = vi.fn(noop);
    render(<FindingsBoard findings={[]} onCreate={onCreate} onUpdate={noop} onDelete={noop} />);
    await u.click(screen.getByRole('button', { name: 'Nuevo hallazgo' }));
    const form = screen.getByRole('form', { name: 'Crear hallazgo' });
    await u.type(within(form).getByLabelText('Titulo'), 'XSS en demo');
    await u.selectOptions(within(form).getByLabelText('Severidad'), 'critical');
    await u.click(within(form).getByRole('button', { name: 'Crear hallazgo' }));
    expect(onCreate).toHaveBeenCalledWith(expect.objectContaining({ title: 'XSS en demo', severity: 'critical', status: 'open' }));
  });

  it('avanza el estado y borra con confirmacion', async () => {
    const u = userEvent.setup();
    const onUpdate = vi.fn(noop);
    const onDelete = vi.fn(noop);
    render(<FindingsBoard findings={list} onCreate={noop} onUpdate={onUpdate} onDelete={onDelete} />);
    await u.click(screen.getByRole('button', { name: 'Marcar corregido' }));
    expect(onUpdate).toHaveBeenCalledWith('1', { status: 'fixed' });
    await u.click(screen.getByRole('button', { name: 'Borrar Alfa' }));
    expect(onDelete).not.toHaveBeenCalled();
    await u.click(screen.getByRole('button', { name: 'Borrar' }));
    expect(onDelete).toHaveBeenCalledWith('1');
  });

  it('escapa titulo y evidencia no confiables', () => {
    const evil = '<img src=x onerror="alert(1)"><script>alert(2)</script>';
    const { container } = render(
      <FindingsBoard findings={[mk({ title: evil, evidence: evil })]} onCreate={noop} onUpdate={noop} onDelete={noop} />,
    );
    expect(container.querySelector('img')).toBeNull();
    expect(container.querySelector('script')).toBeNull();
    expect(screen.getAllByText(evil).length).toBeGreaterThan(0);
  });
});
