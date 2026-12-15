import { useId, useState } from 'react';

export default function LoginPage({ onLogin, expired }: { onLogin: (token: string) => Promise<string | null>; expired: boolean }) {
  const [token, setTokenValue] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const id = useId();
  const submit = async (e: React.SyntheticEvent) => {
    e.preventDefault();
    if (!token.trim()) return;
    setBusy(true);
    setError(await onLogin(token.trim()));
    setBusy(false);
  };
  return (
    <main className="login">
      <form className="card" onSubmit={(e) => void submit(e)}>
        <h1>PayLab</h1>
        <p className="muted">Panel de control del laboratorio de seguridad defensiva. Todos los datos son falsos.</p>
        {expired && !error && <div className="alert alert-warn" role="status">La sesion expiro o el token no es valido. Introduce el token de nuevo.</div>}
        {error && <div className="alert alert-bad" role="alert">{error}</div>}
        <div className="field">
          <label htmlFor={id}>Token de control (LAB_CONTROL_TOKEN)</label>
          <input id={id} type="password" autoComplete="off" value={token} onChange={(e) => setTokenValue(e.target.value)} autoFocus />
        </div>
        <button type="submit" className="btn btn-primary" disabled={busy || !token.trim()}>Entrar</button>
        <p className="muted small">¿No sabes cuál es? Se muestra al arrancar con <code>./scripts/paylab.sh up</code>, y puedes verlo otra vez con <code>./scripts/paylab.sh token</code>.</p>
        <p className="muted small">El token se guarda solo en sessionStorage de esta pestana.</p>
      </form>
    </main>
  );
}
