import type { ShopOrder, ShopProduct } from '@/api/commerce';

const yuan = new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY' });

export const shopPrice = (amountFen: number) => yuan.format(amountFen / 100);
export const shopBenefits = (product: Pick<ShopProduct, 'durationDays' | 'trafficGb' | 'forwardLimit'>) =>
  `${product.durationDays} 天 · ${product.trafficGb} GB · ${product.forwardLimit} 条转发`;

export const shopOrderState: Record<ShopOrder['state'], string> = {
  PENDING: '待支付',
  PAID: '已开通',
  EXPIRED: '已过期',
  REVIEW: '待人工核对',
};

export function openShopCheckout(checkout: { action: string; fields: Record<string, string> }) {
  const destination = new URL(checkout.action);
  if (destination.protocol !== 'https:' || destination.username || destination.password ||
      !/^\/(?:[a-zA-Z0-9_-]+\/)*(?:submit\.php|api\/pay\/submit)$/.test(destination.pathname) || destination.search || destination.hash) {
    throw new Error('Invalid checkout destination');
  }
  const form = document.createElement('form');
  form.action = destination.href;
  form.method = 'POST';
  for (const [name, value] of Object.entries(checkout.fields)) {
    if (!/^[a-z][a-z0-9_]{0,39}$/.test(name) || name === 'submit' || typeof value !== 'string') {
      throw new Error('Invalid checkout field');
    }
    const input = document.createElement('input');
    input.type = 'hidden';
    input.name = name;
    input.value = value;
    form.append(input);
  }
  document.body.append(form);
  try {
    HTMLFormElement.prototype.submit.call(form);
  } finally {
    form.remove();
  }
}

export function parseYuanAmount(input: string): number | null {
  if (!/^\d{1,7}(\.\d{1,2})?$/.test(input)) return null;
  const [whole, decimals = ''] = input.split('.');
  const amountFen = Number(whole) * 100 + Number(decimals.padEnd(2, '0'));
  return amountFen > 0 && amountFen <= 100_000_000 ? amountFen : null;
}
