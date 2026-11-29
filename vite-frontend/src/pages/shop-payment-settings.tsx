import { Button } from '@heroui/button';
import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react';
import { Link } from 'react-router-dom';
import {
  getShopPaymentSettings, saveShopPaymentSettings, type EpayProtocol, type ShopPaymentFields, type ShopPaymentStatus,
} from '@/api/commerce';

type Form = ShopPaymentFields & { merchantKey: string; merchantPrivateKey: string; platformPublicKey: string };
const inputStyle = 'w-full rounded-lg border border-default-200 bg-content1 px-3 py-2 text-sm outline-offset-2 focus-visible:outline-primary';
const emptyKeys = { merchantKey: '', merchantPrivateKey: '', platformPublicKey: '' };

function formFrom(status: ShopPaymentStatus): Form {
  return {
    revision: status.revision, enabled: status.enabled, protocol: status.protocol,
    gatewayUrl: status.gatewayUrl, publicOrigin: status.publicOrigin || window.location.origin,
    merchantId: status.merchantId, paymentType: status.paymentType, ...emptyKeys,
  };
}

function callbackFor(origin: string) {
  try {
    const url = new URL(origin);
    if (url.protocol !== 'https:' || url.pathname !== '/' || url.search || url.hash || url.username || url.password) return '';
    return url.origin + '/api/v1/shop/epay/notify';
  } catch {
    return '';
  }
}

export default function ShopPaymentSettingsPage() {
  const [status, setStatus] = useState<ShopPaymentStatus | null>(null);
  const [form, setForm] = useState<Form | null>(null);
  const [error, setError] = useState('');
  const [message, setMessage] = useState('');
  const [busy, setBusy] = useState(false);
  const inFlight = useRef(false);

  const load = useCallback(async () => {
    setError('');
    setMessage('');
    try {
      const result = await getShopPaymentSettings();
      if (result.code !== 0 || !result.data) {
        setError('支付设置暂时无法加载。');
        return;
      }
      setStatus(result.data);
      setForm(formFrom(result.data));
    } catch {
      setError('支付设置暂时无法加载。');
    }
  }, []);
  useEffect(() => { void load(); }, [load]);

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!form || !status?.configurable || inFlight.current) return;
    inFlight.current = true;
    setBusy(true);
    setError('');
    setMessage('');
    try {
      const result = await saveShopPaymentSettings(form);
      if (result.code !== 0 || !result.data) {
        setError(result.msg || '暂时无法保存支付设置。');
        return;
      }
      setStatus(result.data);
      setForm(formFrom(result.data));
      setMessage(result.data.enabled ? '支付设置已保存，商城已开放下单。' : '支付设置已保存，商城暂停接受新订单。');
    } catch {
      setError('暂时无法保存支付设置。');
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  const v1 = form?.protocol === 'V1';
  const sameProtocol = status?.protocol === form?.protocol;
  const hasMerchantKey = sameProtocol && status?.hasMerchantKey;
  const hasPrivateKey = sameProtocol && status?.hasMerchantPrivateKey;
  const hasPublicKey = sameProtocol && status?.hasPlatformPublicKey;
  const callback = form ? callbackFor(form.publicOrigin) : '';
  const enabled = status?.enabled;
  const configured = status?.hasMerchantKey || status?.hasMerchantPrivateKey;

  return (
    <div className="space-y-6">
      <div className="console-page-heading">
        <div><h1>支付设置</h1><p>连接易支付收银台，买家付款后自动开通套餐。</p></div>
        <Link className="console-page-link" to="/shop/admin/products">返回套餐管理</Link>
      </div>
      {error && <p role="alert" className="text-sm text-danger">{error}{' '}
        <button type="button" className="underline" disabled={busy} onClick={() => void load()}>重新读取设置</button>
      </p>}
      {message && <p role="status" className="text-sm text-success-700">{message}</p>}
      {!form && !error && <p role="status" className="text-sm text-default-600">正在加载设置…</p>}
      {form && status && (
        <form onSubmit={save} aria-busy={busy} className="max-w-3xl space-y-5 rounded-xl border border-default-200 bg-content1 p-5">
          <div className="flex flex-wrap items-center justify-between gap-2 border-b border-divider pb-4">
            <h2 className="font-semibold">易支付接入</h2>
            <span className={enabled ? 'text-sm font-medium text-success-700' : 'text-sm font-medium text-default-600'}>
              {enabled ? '收款已开启' : configured ? '收款已暂停' : '待配置'}
            </span>
          </div>
          {status.source === 'environment' && <p className="text-sm text-default-600">当前使用服务器配置，保存后以这里的设置为准。</p>}
          {!status.configurable && <p className="text-sm text-warning-700" role="status">设置存储暂不可用，请稍后重试。</p>}
          <fieldset disabled={busy || !status.configurable} className="grid gap-4 disabled:opacity-70 sm:grid-cols-2">
            <label className="space-y-1 text-sm">
              <span>接口版本</span>
              <select className={inputStyle} value={form.protocol} onChange={event => {
                const protocol = event.target.value as EpayProtocol;
                setForm({
                  ...form, protocol, ...emptyKeys,
                  paymentType: protocol === 'V2' && form.paymentType === 'qqpay' ? '' : form.paymentType,
                });
              }}>
                <option value="V1">易支付 V1（商户密钥）</option>
                <option value="V2">易支付 V2（RSA）</option>
              </select>
            </label>
            <label className="space-y-1 text-sm">
              <span>支付渠道</span>
              <select className={inputStyle} value={form.paymentType}
                onChange={e => setForm({ ...form, paymentType: e.target.value })}>
                <option value="">由收银台选择</option>
                <option value="alipay">支付宝</option>
                <option value="wxpay">微信支付</option>
                {v1 && <option value="qqpay">QQ 钱包</option>}
              </select>
            </label>
            <label className="space-y-1 text-sm">
              <span>网关地址</span>
              <input className={inputStyle} type="url" required maxLength={512} placeholder="https://pay.example.com"
                value={form.gatewayUrl} onChange={e => setForm({ ...form, gatewayUrl: e.target.value })} />
            </label>
            <label className="space-y-1 text-sm">
              <span>商户号</span>
              <input className={inputStyle} required inputMode="numeric" pattern="[0-9]{1,32}" maxLength={32}
                value={form.merchantId} onChange={e => setForm({ ...form, merchantId: e.target.value })} />
            </label>
            {v1 ? (
              <label className="space-y-1 text-sm sm:col-span-2">
                <span>商户密钥（KEY）</span>
                <input className={inputStyle} type="password" name="epay-merchant-key" autoComplete="new-password"
                  minLength={16} maxLength={512} required={!hasMerchantKey}
                  placeholder={hasMerchantKey ? '已保存，留空沿用' : '填写易支付商户后台提供的 KEY'}
                  value={form.merchantKey} onChange={e => setForm({ ...form, merchantKey: e.target.value })} />
              </label>
            ) : (
              <>
                <label className="space-y-1 text-sm">
                  <span>商户私钥（PKCS#8）</span>
                  <textarea className={inputStyle} rows={3} autoComplete="off" spellCheck={false} maxLength={18000}
                    required={!hasPrivateKey} placeholder={hasPrivateKey ? '已保存，留空沿用' : '粘贴 PEM 或 Base64'}
                    value={form.merchantPrivateKey} onChange={e => setForm({ ...form, merchantPrivateKey: e.target.value })} />
                </label>
                <label className="space-y-1 text-sm">
                  <span>平台公钥（X.509）</span>
                  <textarea className={inputStyle} rows={3} autoComplete="off" spellCheck={false} maxLength={18000}
                    required={!hasPublicKey} placeholder={hasPublicKey ? '已保存，留空沿用' : '粘贴 PEM 或 Base64'}
                    value={form.platformPublicKey} onChange={e => setForm({ ...form, platformPublicKey: e.target.value })} />
                </label>
              </>
            )}
            <label className="space-y-1 text-sm sm:col-span-2">
              <span>面板公开地址</span>
              <input className={inputStyle} type="url" required maxLength={512} value={form.publicOrigin}
                onChange={e => setForm({ ...form, publicOrigin: e.target.value })} />
            </label>
          </fieldset>
          {callback && <label className="block space-y-1 text-sm">
            <span>支付回调地址</span>
            <input className={inputStyle} readOnly value={callback} onFocus={e => e.currentTarget.select()} />
          </label>}
          <label className="flex items-start gap-2 text-sm">
            <input className="mt-1" type="checkbox" checked={form.enabled} disabled={busy || !status.configurable}
              onChange={e => setForm({ ...form, enabled: e.target.checked })} />
            <span>开放下单 <span className="block text-default-600">关闭后，已创建的订单仍可接收付款回调。</span></span>
          </label>
          <Button type="submit" color="primary" isLoading={busy} isDisabled={!status.configurable || busy}>保存支付设置</Button>
        </form>
      )}
    </div>
  );
}
