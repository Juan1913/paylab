import type { PaymentStatus, ProfileStatus } from '../api/types';
import type { Tone } from '../components/ui';

/** Texto para cada pasarela. Lo que no esté aquí usa el nombre tal cual. */
export const GATEWAY_INFO: Record<string, { title: string; desc: string }> = {
  placetopay: { title: 'PlacetoPay', desc: 'WebCheckout: sesión, página de pago, consulta y notificación firmada.' },
  mercadopago: { title: 'Mercado Pago', desc: 'Checkout Pro: preferencia, página de pago, retorno y webhook firmado.' },
  wompi: { title: 'Wompi', desc: 'Colombia: aceptación, transacción, página de pago y evento firmado.' },
  stripe: { title: 'Stripe', desc: 'Checkout Sessions con webhooks firmados con Stripe-Signature.' },
  paypal: { title: 'PayPal', desc: 'Orders v2: OAuth2, orden, captura y webhook firmado.' },
  payu: { title: 'PayU Latam', desc: 'WebCheckout firmado (MD5), Reports API y confirmación por formulario.' },
  transbank: { title: 'Transbank (Webpay)', desc: 'Webpay Plus REST: el comercio confirma la transacción en su servidor.' },
  generic: { title: 'Genérica', desc: 'Perfil propio del laboratorio, sin particularidades de un proveedor.' },
};

export const PROFILE_STATUS_LABEL: Record<ProfileStatus, string> = {
  ready: 'Lista',
  experimental: 'Experimental',
  planned: 'Próximamente',
};
export const PROFILE_STATUS_TONE: Record<ProfileStatus, Tone> = { ready: 'ok', experimental: 'warn', planned: 'muted' };

export const PAYMENT_STATUSES: PaymentStatus[] = ['CREATED', 'PENDING_AUTH', 'THREEDS_REQUIRED', 'APPROVED', 'DECLINED', 'EXPIRED', 'CANCELLED', 'ERROR'];
export const PAYMENT_LABEL: Record<PaymentStatus, string> = {
  CREATED: 'Creado',
  PENDING_AUTH: 'Esperando autorización',
  THREEDS_REQUIRED: 'Requiere 3DS',
  APPROVED: 'Aprobado',
  DECLINED: 'Rechazado',
  EXPIRED: 'Vencido',
  CANCELLED: 'Cancelado',
  ERROR: 'Error',
};
export const PAY_TONE: Record<PaymentStatus, Tone> = { CREATED: 'muted', PENDING_AUTH: 'info', THREEDS_REQUIRED: 'info', APPROVED: 'ok', DECLINED: 'bad', EXPIRED: 'warn', CANCELLED: 'muted', ERROR: 'bad' };

export function gatewayTitle(name: string): string {
  return GATEWAY_INFO[name]?.title ?? name.charAt(0).toUpperCase() + name.slice(1);
}
