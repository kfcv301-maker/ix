import { Button } from '@heroui/button';
import { useCallback, useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import { getManagedShopOrders, type ManagedShopOrder } from '@/api/commerce';
import { ConsoleHeading } from '@/components/console-ui';
import { shopOrderState, shopPrice } from '@/utils/shop';

const reviewReasons: Record<string, string> = {
  ORDER_EXPIRED: '订单过期后收到付款',
  ACCOUNT_UNAVAILABLE: '账号已停用或删除',
  TUNNEL_UNAVAILABLE: '隧道或默认入口域名不可用',
  EXISTING_GRANT: '已有隧道授权，保留原授权',
};

export default function ShopAdminOrdersPage() {
  const [orders, setOrders] = useState<ManagedShopOrder[] | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState(false);

  const refresh = useCallback(async () => {
    setLoading(true);
    try {
      const response = await getManagedShopOrders();
      const loaded = response.code === 0 && Array.isArray(response.data);
      setLoadError(!loaded);
      if (loaded) setOrders(response.data);
    } catch {
      setLoadError(true);
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => { void refresh(); }, [refresh]);

  return (
    <div className="space-y-6">
      <ConsoleHeading title="订单管理" description="查看用户的付款与开通状态，核对异常订单。">
        <Link className="console-page-link" to="/shop/admin/products">套餐管理</Link>
        <Button variant="bordered" size="sm" isLoading={loading} onPress={() => void refresh()}>刷新订单</Button>
      </ConsoleHeading>
      <section aria-label="近期订单" aria-busy={loading} className="rounded-xl border border-default-200 bg-content1 p-5">
        {loadError && <p role="alert" className="mb-3 text-sm text-danger">订单暂时无法加载，请刷新后重试。</p>}
        {orders === null && loading && <p role="status" className="text-sm text-default-600">正在加载订单…</p>}
        {orders?.length === 0 && <p className="text-sm text-default-600">暂无订单。</p>}
        {!!orders?.length && <ul className="divide-y divide-default-200">
          {orders.map(order => <li key={order.id} className="flex flex-wrap items-center justify-between gap-2 py-3 text-sm">
            <div className="min-w-0 space-y-1">
              <p className="break-words font-medium">{order.productName} · {shopPrice(order.amountFen)}</p>
              <p className="break-all text-xs text-default-600">{order.id} · 用户 #{order.userId} · {new Date(order.createdAt).toLocaleString()}</p>
              {order.reviewReason && <p className="break-words text-xs text-warning-700">{reviewReasons[order.reviewReason] || '请核对订单和授权。'}</p>}
            </div>
            <span>{shopOrderState[order.state]}</span>
          </li>)}
        </ul>}
      </section>
    </div>
  );
}
