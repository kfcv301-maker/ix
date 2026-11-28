import { Button } from '@heroui/button';
import { useCallback, useEffect, useRef, useState } from 'react';
import { Link, Navigate, useLocation } from 'react-router-dom';
import { createShopOrder, getShopCatalog, getShopOrders, type ShopOrder, type ShopProduct } from '@/api/commerce';
import { openShopCheckout, shopBenefits, shopOrderState, shopPrice } from '@/utils/shop';

export default function ShopPage({ view = 'catalog' }: { view?: 'catalog' | 'orders' }) {
  const orderView = view === 'orders';
  const [catalog, setCatalog] = useState<{ enabled: boolean; products: ShopProduct[] } | null>(null);
  const [orders, setOrders] = useState<ShopOrder[] | null>(null);
  const [catalogError, setCatalogError] = useState('');
  const [orderError, setOrderError] = useState('');
  const [checkoutError, setCheckoutError] = useState('');
  const [paying, setPaying] = useState<string | null>(null);
  const [selected, setSelected] = useState<ShopProduct | null>(null);
  const checkoutInFlight = useRef(false);
  const location = useLocation();
  const hasReturnParameters = Boolean(location.search || location.hash);
  const checkoutReturn = new URLSearchParams(location.search).has('out_trade_no');

  const refreshOrders = useCallback(async () => {
    const response = await getShopOrders();
    if (response.code === 0 && Array.isArray(response.data)) {
      setOrders(response.data);
      setOrderError('');
    } else {
      setOrderError('暂时无法读取订单，请重试。');
    }
  }, []);

  const refreshCatalog = useCallback(async () => {
    const response = await getShopCatalog();
    if (response.code === 0 && response.data && Array.isArray(response.data.products)) {
      setCatalog(response.data);
      setCatalogError('');
    } else {
      setCatalogError('套餐暂时无法加载，请重试。');
    }
  }, []);

  useEffect(() => {
    if (hasReturnParameters) return;
    if (orderView) void refreshOrders();
    else void refreshCatalog();
  }, [hasReturnParameters, orderView, refreshCatalog, refreshOrders]);

  const awaiting = orders?.some(order => order.state === 'PENDING' && order.expiresAt > Date.now()) ?? false;
  useEffect(() => {
    if (!orderView || !awaiting) return;
    void refreshCatalog();
    const timer = window.setInterval(() => {
      if (document.visibilityState === 'visible') void refreshOrders();
    }, 6000);
    return () => window.clearInterval(timer);
  }, [awaiting, orderView, refreshCatalog, refreshOrders]);

  async function pay(product: Pick<ShopProduct, 'id' | 'amountFen'>) {
    if (checkoutInFlight.current) return;
    checkoutInFlight.current = true;
    setPaying(product.id);
    setCheckoutError('');
    try {
      const response = await createShopOrder(product.id, product.amountFen);
      if (response.code !== 0 || !response.data?.checkout) {
        setCheckoutError(response.msg || '暂时无法创建订单，请重试。');
        return;
      }
      if (response.data.order.amountFen !== product.amountFen) {
        setCheckoutError('订单金额已变化，请刷新后核对。');
        if (orderView) void refreshOrders();
        return;
      }
      openShopCheckout(response.data.checkout);
      setSelected(null);
      if (orderView) void refreshOrders();
    } catch {
      setCheckoutError('暂时无法打开支付页面，请在订单确认后重试。');
    } finally {
      checkoutInFlight.current = false;
      setPaying(null);
    }
  }

  if (hasReturnParameters) {
    // Return parameters only select the destination page. Order status comes from the API.
    return <Navigate to={orderView || checkoutReturn ? '/shop/orders' : '/shop'} replace />;
  }

  return (
    <div className="space-y-7">
      <div className="console-page-heading">
        <div>
          <h1>{orderView ? '我的订单' : '购买套餐'}</h1>
          {!orderView && <p>购买套餐后，可在「我的隧道」查看授权并新建转发。</p>}
        </div>
        {orderView
          ? <Button variant="bordered" size="sm" onPress={() => void refreshOrders()}>刷新订单</Button>
          : <Link className="console-page-link" to="/shop/orders">我的订单</Link>}
      </div>
      {!orderView && (catalogError ? (
        <p role="alert" className="text-sm text-danger">{catalogError} <button type="button" className="underline" onClick={() => void refreshCatalog()}>重新加载</button></p>
      ) : catalog === null ? (
        <p role="status" className="text-sm text-default-600">正在加载套餐…</p>
      ) : !catalog.enabled || catalog.products.length === 0 ? (
        <p className="rounded-xl border border-default-200 bg-content1 p-5 text-sm text-default-600">暂无可购买的套餐。</p>
      ) : (
        <div className="grid gap-4 sm:grid-cols-2 xl:grid-cols-3">
          {catalog.products.map(product => (
            <article key={product.id} className="flex flex-col gap-4 rounded-xl border border-default-200 bg-content1 p-5">
              <div className="min-w-0">
                <h2 className="break-words text-lg font-semibold text-foreground">{product.name}</h2>
                <p className="mt-1 text-sm text-default-600">{shopBenefits(product)}</p>
              </div>
              <div className="flex items-center justify-between gap-3 border-t border-default-200 pt-4">
                <span className="text-xl font-semibold tabular-nums">{shopPrice(product.amountFen)}</span>
                <Button color="primary" size="sm" isDisabled={paying !== null} onPress={() => { setSelected(product); setCheckoutError(''); }}>购买</Button>
              </div>
            </article>
          ))}
        </div>
      ))}
      {!selected && checkoutError && <p className="text-sm text-danger" role="alert">{checkoutError}</p>}
      {selected && (
        <section className="space-y-3 rounded-xl border border-primary/40 bg-content1 p-5" aria-labelledby="checkout-heading">
          <h2 id="checkout-heading" className="font-semibold">确认订单</h2>
          <p className="text-sm text-default-700">{selected.name} · {shopPrice(selected.amountFen)}</p>
          {checkoutError && <p className="text-sm text-danger" role="alert">{checkoutError}</p>}
          <div className="flex flex-wrap gap-2">
            <Button color="primary" size="sm" isLoading={paying === selected.id} isDisabled={paying !== null}
              onPress={() => void pay(selected)}>前往支付</Button>
            <Button variant="light" size="sm" isDisabled={paying !== null} onPress={() => setSelected(null)}>取消</Button>
          </div>
        </section>
      )}
      {orderView && <section aria-label="订单列表" className="rounded-xl border border-default-200 bg-content1 p-5">
        {catalogError && awaiting && <p role="status" className="mb-3 text-sm text-default-600">
          暂时无法获取付款状态。 <button type="button" className="underline" onClick={() => void refreshCatalog()}>重试</button>
        </p>}
        {orderError ? <p className="text-sm text-danger" role="alert">{orderError}</p> :
          orders === null ? <p className="text-sm text-default-600">正在加载订单…</p> :
          orders.length === 0 ? <p className="text-sm text-default-600">暂无订单。</p> :
          <ul className="divide-y divide-default-200">
            {orders.map(order => <li key={order.id} className="flex flex-wrap items-center justify-between gap-2 py-3">
              <div className="min-w-0">
                <p className="break-words font-medium">{order.productName}</p>
                <p className="break-all text-xs text-default-600">{order.id} · {new Date(order.createdAt).toLocaleString()}</p>
              </div>
              <div className="flex flex-wrap items-center gap-3 text-sm">
                <span>{shopPrice(order.amountFen)}</span>
                {order.state === 'PAID' ? <Link className="text-primary underline" to="/tunnel">查看隧道</Link> :
                  order.state === 'PENDING' && catalog?.enabled && order.expiresAt > Date.now() ?
                    <Button size="sm" variant="light" isDisabled={paying !== null}
                      onPress={() => void pay({ id: order.productId, amountFen: order.amountFen })}>继续支付</Button> :
                    <span className={order.state === 'REVIEW' ? 'text-warning-700' : 'text-default-600'}>{shopOrderState[order.state]}</span>}
              </div>
            </li>)}
          </ul>}
      </section>}
    </div>
  );
}
