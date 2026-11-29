import Network from '@/api/network';

export interface ShopProduct {
  id: string;
  name: string;
  amountFen: number;
  currency: 'CNY';
  durationDays: number;
  trafficGb: number;
  forwardLimit: number;
}

export interface ManagedShopProduct extends Omit<ShopProduct, 'currency'> {
  tunnelId: number;
  enabled: boolean;
}

export interface ShopOrder {
  id: string;
  productId: string;
  productName: string;
  amountFen: number;
  currency: 'CNY';
  state: 'PENDING' | 'PAID' | 'EXPIRED' | 'REVIEW';
  createdAt: number;
  expiresAt: number;
}

export interface ManagedShopOrder extends Omit<ShopOrder, 'productId'> {
  userId: number;
  tunnelId: number;
  reviewReason?: string | null;
}

export const getRegistrationStatus = () => Network.get<{ enabled: boolean }>('/registration/status');
export const requestRegistrationCode = (email: string) => Network.post('/registration/code', { email });
export const registerAccount = (data: { email: string; code: string; username: string; password: string }) =>
  Network.post('/registration/complete', data);

export const getShopCatalog = () => Network.post<{ enabled: boolean; products: ShopProduct[] }>('/shop/catalog');
export const getShopOrders = () => Network.post<ShopOrder[]>('/shop/orders');
export const createShopOrder = (productId: string, expectedAmountFen: number) => Network.post<{
  order: ShopOrder;
  checkout: { action: string; fields: Record<string, string> };
}>('/shop/orders/create', { productId, expectedAmountFen });
export const getManagedShopProducts = () =>
  Network.post<{ configured: boolean; products: ManagedShopProduct[]; tunnels: { id: number; name: string }[] }>('/shop/admin/products');
export const saveManagedShopProduct = (data: Omit<ManagedShopProduct, 'id' | 'currency'> & { id?: string }) =>
  Network.post<ManagedShopProduct>('/shop/admin/products/save', data);
export const getManagedShopOrders = () => Network.post<ManagedShopOrder[]>('/shop/admin/orders');

export type EpayProtocol = 'V1' | 'V2';

export interface ShopPaymentFields {
  protocol: EpayProtocol;
  revision: number;
  enabled: boolean;
  gatewayUrl: string;
  publicOrigin: string;
  merchantId: string;
  paymentType: string;
}

export interface ShopPaymentStatus extends ShopPaymentFields {
  source: 'none' | 'environment' | 'panel' | 'unavailable';
  configurable: boolean;
  hasMerchantKey: boolean;
  hasMerchantPrivateKey: boolean;
  hasPlatformPublicKey: boolean;
  notifyUrl: string;
}

export const getShopPaymentSettings = () => Network.post<ShopPaymentStatus>('/shop/admin/payment');
export const saveShopPaymentSettings = (data: ShopPaymentFields & {
  merchantKey: string;
  merchantPrivateKey: string;
  platformPublicKey: string;
}) => Network.post<ShopPaymentStatus>('/shop/admin/payment/save', data);
