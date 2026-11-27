import { Button } from '@heroui/button';
import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react';
import { Link, Navigate } from 'react-router-dom';
import {
  getManagedShopOrders, getManagedShopProducts, saveManagedShopProduct,
  type ManagedShopOrder, type ManagedShopProduct,
} from '@/api/commerce';
import { parseYuanAmount, shopBenefits, shopOrderState, shopPrice } from '@/utils/shop';
import { isAdmin } from '@/utils/auth';

interface SellableTunnel { id: number; name: string }
interface ProductForm {
  id?: string; name: string; tunnelId: string; price: string;
  durationDays: string; trafficGb: string; forwardLimit: string; enabled: boolean;
}

const blankProduct: ProductForm = {
  name: '', tunnelId: '', price: '', durationDays: '30', trafficGb: '100', forwardLimit: '10', enabled: false,
};
const inputStyle = 'w-full rounded-lg border border-default-200 bg-content1 px-3 py-2 text-sm outline-offset-2 focus-visible:outline-primary';

const numberFields = [
  { key: 'durationDays', label: '有效天数' },
  { key: 'trafficGb', label: '流量额度（GB）' },
  { key: 'forwardLimit', label: '转发条数' },
] as const;

const reviewReasons: Record<string, string> = {
  ORDER_EXPIRED: '订单过期后收到付款',
  ACCOUNT_UNAVAILABLE: '账号已停用或删除',
  TUNNEL_UNAVAILABLE: '隧道或默认入口域名不可用',
  EXISTING_GRANT: '已有隧道授权，保留原授权',
};

export default function ShopAdminPage() {
  const admin = isAdmin();
  const [items, setItems] = useState<ManagedShopProduct[] | null>(null);
  const [orders, setOrders] = useState<ManagedShopOrder[] | null>(null);
  const [tunnels, setTunnels] = useState<SellableTunnel[]>([]);
  const [configured, setConfigured] = useState(false);
  const [form, setForm] = useState<ProductForm | null>(null);
  const [busy, setBusy] = useState(false);
  const [loadError, setLoadError] = useState('');
  const [error, setError] = useState('');
  const [saved, setSaved] = useState(false);
  const inFlight = useRef(false);

  const refresh = useCallback(async () => {
    const [products, ordersReply] = await Promise.all([
      getManagedShopProducts(), getManagedShopOrders(),
    ]);
    const loaded = products.code === 0 && Array.isArray(products.data?.products) && Array.isArray(products.data?.tunnels);
    setLoadError(!loaded || ordersReply.code !== 0 ? '部分数据加载失败，请刷新后重试。' : '');
    if (loaded) {
      setItems(products.data.products);
      setConfigured(products.data.configured);
      setTunnels(products.data.tunnels);
    }
    if (ordersReply.code === 0 && Array.isArray(ordersReply.data)) setOrders(ordersReply.data);
  }, []);

  useEffect(() => { if (admin) void refresh(); }, [admin, refresh]);
  if (!admin) return <Navigate to="/dashboard" replace />;

  function begin(product?: ManagedShopProduct) {
    setError('');
    setSaved(false);
    setForm(product ? {
      id: product.id, name: product.name, tunnelId: String(product.tunnelId), price: (product.amountFen / 100).toFixed(2),
      durationDays: String(product.durationDays), trafficGb: String(product.trafficGb),
      forwardLimit: String(product.forwardLimit), enabled: product.enabled,
    } : { ...blankProduct });
  }

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!form || inFlight.current) return;
    const amount = parseYuanAmount(form.price.trim());
    if (amount === null || !/^\d+$/.test(form.tunnelId) || !form.name.trim() ||
        numberFields.some(({ key }) => !/^\d{1,8}$/.test(form[key]) || Number(form[key]) <= 0)) {
      setError('请核对套餐价格、隧道和授权额度。');
      return;
    }
    inFlight.current = true;
    setBusy(true);
    setError('');
    try {
      const result = await saveManagedShopProduct({
        id: form.id, name: form.name.trim(), tunnelId: Number(form.tunnelId), amountFen: amount, enabled: form.enabled,
        durationDays: Number(form.durationDays), trafficGb: Number(form.trafficGb), forwardLimit: Number(form.forwardLimit),
      });
      if (result.code !== 0) {
        setError(result.msg || '暂时无法保存套餐。');
        return;
      }
      setSaved(true);
      setForm(null);
      await refresh();
    } finally {
      setBusy(false);
      inFlight.current = false;
    }
  }

  return (
    <div className="space-y-6">
      <div className="console-page-heading">
        <div><h1>套餐与订单</h1><p>给隧道设置套餐价格、有效期、流量和转发条数。</p></div>
        <Button color="primary" size="sm" isDisabled={busy || tunnels.length === 0} onPress={() => begin()}>添加套餐</Button>
      </div>
      {items !== null && !configured && <p role="status" className="rounded-xl border border-default-200 bg-content1 p-4 text-sm text-default-700">可以先建立套餐。易支付配置完成后，买家才能付款。</p>}
      {items !== null && tunnels.length === 0 && <p className="text-sm text-default-600">暂无可售隧道。请在 <Link className="text-primary underline" to="/tunnel">隧道管理</Link> 启用共享隧道并设置默认入口域名。</p>}
      {loadError && <p role="alert" className="text-sm text-danger">{loadError} <button type="button" onClick={() => void refresh()} className="underline">刷新</button></p>}
      {saved && <p className="text-sm text-success-700" role="status">套餐已保存。</p>}
      {form && (
        <form onSubmit={save} aria-busy={busy} className="space-y-4 rounded-xl border border-default-200 bg-content1 p-5">
          <h2 className="font-semibold">{form.id ? '编辑套餐' : '添加套餐'}</h2>
          <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
            <label className="space-y-1 text-sm"><span>套餐名称</span>
              <input className={inputStyle} required disabled={busy} maxLength={48} value={form.name}
                onChange={event => setForm({ ...form, name: event.target.value })} />
            </label>
            <label className="space-y-1 text-sm"><span>授权隧道</span>
              <select className={inputStyle} disabled={busy} required value={form.tunnelId}
                onChange={event => setForm({ ...form, tunnelId: event.target.value })}>
                <option value="">请选择共享隧道</option>
                {form.tunnelId && !tunnels.some(tunnel => String(tunnel.id) === form.tunnelId) &&
                  <option value={form.tunnelId}>隧道 #{form.tunnelId}（当前不可售）</option>}
                {tunnels.map(tunnel => <option key={tunnel.id} value={tunnel.id}>{tunnel.name}</option>)}
              </select>
            </label>
            <label className="space-y-1 text-sm"><span>价格（元）</span>
              <input className={inputStyle} required disabled={busy} inputMode="decimal" maxLength={10} value={form.price}
                onChange={event => setForm({ ...form, price: event.target.value })} />
            </label>
            {numberFields.map(({ key, label }) => <label key={key} className="space-y-1 text-sm"><span>{label}</span>
              <input className={inputStyle} required disabled={busy} inputMode="numeric" maxLength={8} value={form[key]}
                onChange={event => setForm({ ...form, [key]: event.target.value })} />
            </label>)}
          </div>
          <p className="text-xs text-default-600">上架前，请先给共享隧道设置默认入口域名。</p>
          <label className="flex items-center gap-2 text-sm">
            <input type="checkbox" checked={form.enabled} disabled={busy} onChange={event => setForm({ ...form, enabled: event.target.checked })} />上架销售
          </label>
          {error && <p className="text-sm text-danger" role="alert">{error}</p>}
          <div className="flex gap-2">
            <Button size="sm" color="primary" type="submit" isLoading={busy} isDisabled={busy}>保存套餐</Button>
            <Button size="sm" variant="light" isDisabled={busy} onPress={() => setForm(null)}>取消</Button>
          </div>
        </form>
      )}
      <section className="rounded-xl border border-default-200 bg-content1 p-5">
        <h2 className="mb-3 font-semibold">套餐</h2>
        {items === null ? <p className="text-sm text-default-600">正在加载套餐…</p> :
          items.length === 0 ? <p className="text-sm text-default-600">暂无套餐。</p> :
          <ul className="divide-y divide-default-200">
            {items.map(item => <li key={item.id} className="flex flex-wrap items-center justify-between gap-2 py-3">
              <div className="min-w-0"><p className="break-words font-medium">{item.name}</p><p className="text-sm text-default-600">{shopBenefits(item)} · {shopPrice(item.amountFen)}</p></div>
              <div className="flex items-center gap-3 text-sm"><span>{item.enabled ? '已上架' : '已下架'}</span>
                <Button size="sm" variant="bordered" isDisabled={busy} onPress={() => begin(item)}>编辑</Button></div>
            </li>)}
          </ul>}
      </section>
      <section className="rounded-xl border border-default-200 bg-content1 p-5">
        <div className="mb-3 flex items-center justify-between gap-2"><h2 className="font-semibold">近期订单</h2>
          <Button size="sm" variant="bordered" onPress={() => void refresh()}>刷新</Button></div>
        {orders === null ? <p className="text-sm text-default-600">正在加载订单…</p> :
          orders.length === 0 ? <p className="text-sm text-default-600">暂无订单。</p> :
          <ul className="divide-y divide-default-200">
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
