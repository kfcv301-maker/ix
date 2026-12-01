import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react';
import { Button } from '@heroui/button';
import { Modal, ModalBody, ModalContent, ModalFooter, ModalHeader } from '@heroui/modal';
import { Link } from 'react-router-dom';
import toast from 'react-hot-toast';
import { getTunnelList } from '@/api';
import {
  changePoolServerAddress, configurePool, enrollPoolServers, getConfiguredPool, listConfiguredPools, setPoolServerRetirement,
  getPoolEnrollment, savePoolEnrollment, type ConfiguredPool, type ConfiguredServer, type PoolEnrollment, type PoolSettings,
} from '@/api/traffic-pools';
import { ConsoleIcon } from '@/components/console-ui';
import { JwtUtil } from '@/utils/jwt';
import { newForwardPath } from '@/utils/forward-workflow';
import './traffic-pools.css';

const GB = 1_000_000_000;
const MAX_BATCH = 16;
const number = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 2 });
const states: Record<string, { label: string; tone: string }> = {
  installing: { label: '安装中', tone: 'warn' },
  failed: { label: '安装失败', tone: 'offline' },
  healthy: { label: '在线', tone: '' },
  offline: { label: '离线', tone: 'offline' },
  report_stale: { label: '离线', tone: 'offline' },
  maintenance: { label: '已停用', tone: 'muted' },
  draining: { label: '下架等待中', tone: 'warn' },
  retired: { label: '已移出入口', tone: 'muted' },
  missing: { label: '离线', tone: 'offline' },
};
const tcpStates: Record<string, string> = {
  reachable: 'TCP 可达', timeout: '连接超时', connect_error: '连接失败',
  network_error: '网络错误', invalid: '公网 IP 无效',
};
const dnsStates: Record<string, string> = {
  disabled: '未配置解析',
  synced: '解析已同步',
  syncing: '解析同步中',
  waiting_checks: '解析同步中',
  dns_error: '解析同步失败',
};

const gb = (bytes: number) => number.format(bytes / GB) + ' GB';
const time = (ms: number | null | undefined) => ms ? new Date(ms).toLocaleString('zh-CN', { hour12: false }) : '暂无';
const percent = (value: number | null | undefined) => value == null ? '—' : number.format(value) + '%';
const count = (value: number | null | undefined) => value == null ? '—' : number.format(value);
const uptime = (seconds: number) => seconds >= 86400 ? Math.floor(seconds / 86400) + ' 天 ' + Math.floor(seconds % 86400 / 3600) + ' 小时'
  : Math.floor(seconds / 3600) + ' 小时 ' + Math.floor(seconds % 3600 / 60) + ' 分钟';

function ServerDetails({ server }: { server: ConfiguredServer }) {
  const probe = server.probe;
  const monitor = server.monitor;
  const quota = server.providerQuota;
  return <details className="pool-server-details">
    <summary>监控与探测详情</summary>
    <div className="pool-monitor-grid">
      <section>
        <h3>节点监控</h3>
        <dl>
          <dt>最近上报</dt><dd>{time(probe?.lastReportAt ?? monitor?.reportedAt)}{probe && (probe.reporting ? ' · 正常' : ' · 当前无新上报')}</dd>
          <dt>CPU / 内存</dt><dd>{percent(monitor?.cpuPercent)} / {percent(monitor?.memoryPercent)}</dd>
          <dt>运行时间</dt><dd>{monitor ? uptime(monitor.uptime) : '—'}</dd>
          <dt>TCP / UDP 连接</dt><dd>{count(monitor?.tcpConnections)} / {count(monitor?.udpConnections)}</dd>
          <dt>网卡累计接收 / 发送</dt><dd>{monitor?.rxBytes == null ? '—' : gb(monitor.rxBytes)} / {monitor?.txBytes == null ? '—' : gb(monitor.txBytes)}</dd>
        </dl>
      </section>
      <section>
        <h3>入口探测</h3>
        <dl>
          <dt>目标地址</dt><dd><code>{server.ip ? (server.ip.includes(':') ? '[' + server.ip + ']' : server.ip) + (probe?.port ? ':' + probe.port : '') : '—'}</code></dd>
          <dt>最近一次 TCP</dt><dd>{probe?.result ? tcpStates[probe.result] ?? '未知' : '等待探测'}
            {probe?.elapsedMs != null && ' · ' + (probe.elapsedMs === 0 ? '<1' : count(probe.elapsedMs)) + ' ms'}</dd>
          <dt>探测时间</dt><dd>{time(probe?.checkedAt)}</dd>
          <dt>进池 / 下架判定</dt><dd>{probe ? '成功 ' + probe.successes + '/' + probe.recoveryThreshold + ' · 失败 ' + probe.failures + '/' + probe.failureThreshold : '—'}</dd>
          <dt>Agent 规则清单</dt><dd>{probe?.inventoryAt ? 'TCP ' + probe.tcpRules + '/' + probe.rulesExpected + ' · UDP ' + probe.udpRules + '/' + probe.rulesExpected : '等待 Agent 清单'}</dd>
          <dt>规则清单时间</dt><dd>{time(probe?.inventoryAt)}</dd>
        </dl>
      </section>
      <section>
        <h3>流量</h3>
        <dl>
          <dt>云商已用 / 总额</dt><dd>{quota ? gb(quota.usedBytes) + ' / ' + gb(quota.totalBytes) : '暂无云商用量'}</dd>
          <dt>云商剩余</dt><dd>{quota ? gb(quota.remainingBytes) : '—'}</dd>
          <dt>云商同步时间</dt><dd>{time(quota?.syncedAt)}{server.providerQuotaStale && ' · 数据已过期'}</dd>
          <dt>本周期网卡估算</dt><dd>{gb(server.usedBytes)}</dd>
        </dl>
      </section>
    </div>
  </details>;
}

type TunnelOption = { id: number; name: string; inIp: string; type: number; status: number; ownerUserId?: number | null };
type ServerRow = { key: number; ip: string; port: string; username: string; password: string; used: string; quota: string; error?: string };
type ServerDialog = { pool: ConfiguredPool; rows: ServerRow[]; mode: 'add' | 'retry' | 'address'; target?: ConfiguredServer };

function serverRow(key: number, server?: ConfiguredServer): ServerRow {
  return { key, ip: server?.ip ?? '', port: String(server?.port ?? 22), username: 'root',
    password: '', used: '', quota: '' };
}

function poolSettings(pool?: ConfiguredPool): PoolSettings {
  return { id: pool?.id ?? '', name: pool?.name ?? '', domain: pool?.domain ?? '', zoneId: '',
    token: '', revision: pool?.revision ?? 0, tunnelId: pool?.tunnelId ?? null, preferredEntries: pool?.preferredEntries ?? 0 };
}

export default function ManagedTrafficPoolPage() {
  const admin = JwtUtil.getRoleIdFromToken() === 0;
  const [pools, setPools] = useState<ConfiguredPool[] | null>(null);
  const [selected, setSelected] = useState('');
  const [detail, setDetail] = useState<{ pool: ConfiguredPool; servers: ConfiguredServer[] } | null>(null);
  const [tunnels, setTunnels] = useState<TunnelOption[]>([]);
  const [settings, setSettings] = useState<PoolSettings | null>(null);
  const [servers, setServers] = useState<ServerDialog | null>(null);
  const [installPool, setInstallPool] = useState<ConfiguredPool | null>(null);
  const [enrollment, setEnrollment] = useState<PoolEnrollment | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [formError, setFormError] = useState('');
  const nextRow = useRef(1);
  const enrollmentRequest = useRef(0);
  const detailRequest = useRef(0);
  const listRequest = useRef(0);

  const reloadPools = useCallback(async () => {
    const request = ++listRequest.current;
    try {
      const reply = await listConfiguredPools();
      if (request !== listRequest.current) return;
      if (reply.code !== 0) throw new Error(reply.msg);
      setPools(reply.data);
      setSelected(current => reply.data.some(pool => pool.id === current) ? current : reply.data[0]?.id ?? '');
      setError('');
    } catch (failure) {
      if (request === listRequest.current) setError(failure instanceof Error ? failure.message : '无法读取流量池');
    }
  }, []);

  const reloadDetail = useCallback(async (id: string) => {
    const request = ++detailRequest.current;
    try {
      const reply = await getConfiguredPool(id);
      if (request !== detailRequest.current) return;
      if (reply.code !== 0) throw new Error(reply.msg);
      setDetail(reply.data);
      setError('');
    } catch (failure) {
      if (request === detailRequest.current) setError(failure instanceof Error ? failure.message : '无法读取服务器');
    }
  }, []);

  useEffect(() => {
    if (!admin) return;
    void reloadPools();
    void getTunnelList().then(reply => {
      if (reply.code === 0 && Array.isArray(reply.data)) setTunnels(reply.data);
    }).catch(() => {});
    return () => { ++listRequest.current; };
  }, [admin, reloadPools]);

  useEffect(() => {
    if (!admin || !selected) return;
    let active = true;
    let timer: number;
    const refresh = async () => {
      await reloadDetail(selected);
      if (active) timer = window.setTimeout(refresh, 5000);
    };
    void refresh();
    return () => { active = false; ++detailRequest.current; window.clearTimeout(timer); };
  }, [admin, selected, reloadDetail]);

  const current = detail?.pool.id === selected ? detail : null;
  const pool = current?.pool ?? pools?.find(item => item.id === selected);
  const settingsPool = pool?.id === settings?.id ? pool : pools?.find(item => item.id === settings?.id);
  const assigned = new Set(pools?.map(item => item.tunnelId));
  const candidateDomain = settings?.domain.trim().toLowerCase().replace(/\.$/, '');
  const candidates = tunnels.filter(tunnel => tunnel.type === 1 && tunnel.status === 1 && tunnel.ownerUserId == null
    && !assigned.has(tunnel.id) && tunnel.inIp?.toLowerCase() === candidateDomain);
  const openServers = (target: ConfiguredPool, server?: ConfiguredServer, mode: ServerDialog['mode'] = 'add') => {
    setFormError('');
    const row = serverRow(nextRow.current++, server);
    if (mode === 'address') row.ip = '';
    setServers({ pool: target, rows: [row], mode, target: server });
  };
  const openSettings = (target?: ConfiguredPool) => {
    void getTunnelList().then(reply => {
      if (reply.code === 0 && Array.isArray(reply.data)) setTunnels(reply.data);
    }).catch(() => {});
    setFormError('');
    setSettings(poolSettings(target));
  };
  const openInstall = async (target: ConfiguredPool) => {
    const request = ++enrollmentRequest.current;
    setFormError('');
    setInstallPool(target);
    setEnrollment(null);
    try {
      const reply = await getPoolEnrollment(target.id);
      if (request !== enrollmentRequest.current) return;
      if (reply.code !== 0) throw new Error(reply.msg || '无法读取接入设置');
      setEnrollment(reply.data);
    } catch (failure) {
      if (request === enrollmentRequest.current) {
        setFormError(failure instanceof Error ? failure.message : '无法读取接入设置');
      }
    }
  };
  const saveInstallation = async (rotateKey = false) => {
    if (!installPool || !enrollment || busy) return;
    if (rotateKey && !window.confirm('重置密钥后，已经复制的池安装命令会失效。确定重置？')) return;
    setBusy(true);
    setFormError('');
    try {
      const reply = await savePoolEnrollment({ id: installPool.id, revision: enrollment.revision,
        panelOrigin: window.location.origin, replacementScript: enrollment.replacementScript, rotateKey });
      if (reply.code !== 0) throw new Error(reply.msg || '无法保存接入设置');
      setEnrollment(reply.data);
      toast.success(rotateKey ? '安装密钥已重置' : '接入设置已保存');
      void reloadPools();
      void reloadDetail(installPool.id);
    } catch (failure) {
      setFormError(failure instanceof Error ? failure.message : '无法保存接入设置');
    } finally {
      setBusy(false);
    }
  };
  const retireServer = async (target: ConfiguredPool, server: ConfiguredServer, retire: boolean) => {
    if (busy) return;
    if (retire && !window.confirm('先撤下这台服务器的 DNS。确认撤下后规则至少保留 30 分钟，并等现有连接结束。确定下架？')) return;
    setBusy(true);
    try {
      const reply = await setPoolServerRetirement({ id: target.id, nodeId: server.id, retire });
      if (reply.code !== 0) throw new Error(reply.msg || '更新下架状态失败');
      toast.success(retire ? '已提交下架' : '已取消下架');
      await reloadDetail(target.id);
    } catch (failure) {
      toast.error(failure instanceof Error ? failure.message : '更新下架状态失败');
    } finally {
      setBusy(false);
    }
  };
  const copyInstallation = async (value: string) => {
    try {
      await navigator.clipboard.writeText(value);
      toast.success('已复制');
    } catch {
      toast.error('自动复制失败，请选中文本复制');
    }
  };
  const close = () => {
    if (busy) return;
    ++enrollmentRequest.current;
    setServers(null);
    setSettings(null);
    setInstallPool(null);
    setEnrollment(null);
    setFormError('');
  };
  const updateRow = (key: number, field: 'ip' | 'port' | 'username' | 'password' | 'used' | 'quota', value: string) =>
    setServers(form => form && ({ ...form, rows: form.rows.map(row => row.key === key ? { ...row, [field]: value, error: undefined } : row) }));

  const save = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!settings || busy) return;
    setBusy(true);
    setFormError('');
    try {
      const reply = await configurePool({ ...settings, name: settings.name.trim(), domain: settings.domain.trim(),
        zoneId: settings.zoneId.trim(), token: settings.token.trim() });
      if (reply.code !== 0) throw new Error(reply.msg || '保存流量池失败');
      const saved = reply.data;
      setPools(items => [...(items ?? []).filter(item => item.id !== saved.id), saved]);
      setSelected(saved.id);
      setSettings(null);
      toast.success(settings.id ? '流量池设置已保存' : '流量池已创建');
      if (!settings.id) void openInstall(saved);
      if (selected === saved.id) void reloadDetail(saved.id);
      void reloadPools();
    } catch (failure) {
      setFormError(failure instanceof Error ? failure.message : '保存流量池失败');
    } finally {
      setBusy(false);
    }
  };

  const add = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!servers || busy) return;
    setBusy(true);
    setFormError('');
    try {
      if (servers.mode === 'address' && servers.target) {
        const { ip, username, password } = servers.rows[0];
        const reply = await changePoolServerAddress({ id: servers.pool.id, nodeId: servers.target.id, ip: ip.trim(), username, password });
        if (reply.code !== 0) throw new Error(reply.msg || '更新 IP 失败');
        setServers(null);
        toast.success('已更新绑定 IP，解析会自动同步');
        if (selected === servers.pool.id) void reloadDetail(servers.pool.id);
        return;
      }
      const reply = await enrollPoolServers(servers.pool.id, servers.rows.map(row => ({
        ip: row.ip.trim(), port: Number(row.port), username: row.username.trim(),
        password: row.password, panelOrigin: window.location.origin,
        usedBytes: Math.round(Number(row.used) * GB), quotaBytes: Math.round(Number(row.quota) * GB),
      })));
      if (reply.code !== 0) throw new Error(reply.msg || '提交安装失败');
      const results = new Map(reply.data.map(item => [item.index, item]));
      const pending = servers.rows.flatMap((row, index) => {
        const result = results.get(index);
        return result?.accepted ? [] : [{ ...row, password: '', error: result?.message ?? '提交结果未知，请刷新后重试' }];
      });
      const accepted = servers.rows.length - pending.length;
      if (accepted) toast.success(accepted + ' 台服务器已提交安装');
      setServers(pending.length ? { ...servers, rows: pending } : null);
      if (selected === servers.pool.id) void reloadDetail(servers.pool.id);
    } catch (failure) {
      setFormError(failure instanceof Error ? failure.message : '提交安装失败');
    } finally {
      setBusy(false);
    }
  };

  if (!admin) return <div className="pool-page"><h1>无权访问</h1></div>;
  const rows = current?.servers ?? [];
  const online = rows.filter(server => server.probe?.reporting).length;
  const published = rows.filter(server => server.published === true);
  const isServing = (server: ConfiguredServer) => server.published === true
    && server.status === 'healthy' && server.probe?.reporting === true;
  const serving = published.filter(isServing);
  const freshQuota = (server: ConfiguredServer) => server.providerQuota && !server.providerQuotaStale
    ? server.providerQuota : null;
  const eligibleQuota = serving.flatMap(server => {
    const quota = freshQuota(server);
    return quota?.running === true ? [quota] : [];
  });
  const unknownQuota = serving.filter(server => freshQuota(server)?.running == null).length;
  const previousAddressCount = rows.filter(server => server.previousAddressPublished).length;
  const pendingQuota = rows.filter(server => !isServing(server)).reduce((sum, server) => {
    const quota = freshQuota(server);
    return quota?.running === true ? sum + quota.remainingBytes : sum;
  }, 0);
  const available = eligibleQuota.reduce((total, quota) => total + quota.remainingBytes, 0);

  return <div className="pool-page pool-setup">
    <header className="pool-hero">
      <div className="pool-hero-title">
        <span className="pool-hero-mark" aria-hidden="true"><ConsoleIcon name="traffic-pools" size={22}/></span>
        <div><h1>流量池</h1><p className="pool-muted">每个池绑定一个域名和一条隧道，可挂载多台服务器。</p></div>
      </div>
      <Button color="primary" onPress={() => openSettings()} startContent={<ConsoleIcon name="plus"/>}>添加流量池</Button>
    </header>
    {error && <p className="pool-alert" role="alert">{error}</p>}
    {!pools && !error && <p className="pool-muted">正在加载流量池…</p>}
    {pools?.length === 0 && <section className="pool-card pool-empty">
      <h2>还没有流量池</h2>
      <p className="pool-muted">先设置入口域名、DNS 和隧道，再添加服务器。</p>
    </section>}
    {!!pools?.length && <div className="pool-tabs" aria-label="选择流量池">
      {pools.map(item => <Button key={item.id} size="sm" variant={item.id === selected ? 'solid' : 'light'}
        color={item.id === selected ? 'primary' : 'default'} aria-pressed={item.id === selected}
        onPress={() => setSelected(item.id)}>{item.name}</Button>)}
    </div>}
    {pool && <>
      <section className="pool-card" aria-label="流量池设置">
        <div className="pool-card-head"><h2>{pool.name}</h2>
          <Button size="sm" variant="light" onPress={() => openSettings(pool)}>池设置</Button>
        </div>
        <div className="pool-setup-summary">
          <div><span className="pool-muted">入口域名</span><code>{pool.domain || '未配置'}</code></div>
          <div><span className="pool-muted">隧道</span><strong>{pool.tunnelId
            ? tunnels.find(tunnel => tunnel.id === pool.tunnelId)?.name ?? ('隧道 #' + pool.tunnelId)
            : '首台服务器安装后创建'}</strong></div>
          <div><span className="pool-muted">DNS</span><strong>{dnsStates[pool.dnsStatus] ?? '解析同步中'}</strong></div>
          <div><span className="pool-muted">新连接入口</span><strong>{pool.preferredEntries
            ? '余量较少优先 · ' + pool.preferredEntries + ' 台' : '全部健康入口'}</strong></div>
        </div>
      </section>
      <section className="pool-card" aria-label="服务器列表">
        <div className="pool-card-head">
          <div><h2>服务器</h2>{current && <p className="pool-muted">{online} 台在线 / 共 {rows.length} 台
            {pool.dnsStatus === 'synced' && (' · ' + published.length + ' 台已加入解析')}</p>}</div>
          <div className="pool-row-actions">
            <Button size="sm" variant="light" onPress={() => pool.hasToken && pool.domain ? openServers(pool) : openSettings(pool)}>
              SSH 添加
            </Button>
            <Button size="sm" color="primary" onPress={() => pool.hasToken && pool.domain ? void openInstall(pool) : openSettings(pool)}>
              安装命令
            </Button>
          </div>
        </div>
        {current && <div className="pool-quota-summary" aria-label="流量池余量">
          <div>可用入口云商余量 <strong>{pool.dnsStatus === 'synced' && (eligibleQuota.length > 0 || unknownQuota === 0) ? gb(available) : '待核实'}</strong>
            <span className="pool-muted"> · {pool.dnsStatus === 'synced'
              ? eligibleQuota.filter(quota => !quota.exhausted).length + ' 台有已核实余量'
                + (unknownQuota ? '，另有 ' + unknownQuota + ' 台额度待核实' : '')
              : '等待解析确认'}</span></div>
          {pendingQuota > 0 && <div className="pool-muted">其余机器已核实云商余量 {gb(pendingQuota)}</div>}
          {previousAddressCount > 0 && <div className="pool-muted">{previousAddressCount} 台机器仍有旧地址在解析</div>}
        </div>}
        {!current && <p className="pool-muted">正在加载服务器…</p>}
        {current && rows.length === 0 && <p className="pool-muted pool-empty">复制本池安装命令，在需要挂载的服务器上用 root 执行。</p>}
        {current && pool.tunnelId && pool.probePort === 0 && rows.some(row => row.status !== 'installing' && row.status !== 'failed') &&
          <p className="pool-alert">请先为这条隧道 <Link className="text-primary underline" to={newForwardPath(pool.tunnelId)}>新建转发</Link>，端口检测通过后会自动加入解析。</p>}
        {rows.map(server => {
          const state = states[server.status] ?? { label: '检查中', tone: 'warn' };
          const quota = server.providerQuota;
          const probe = server.probe;
          const recentProbe = server.status === 'healthy' && probe?.port ? probe : null;
          const label = recentProbe?.result
            ? `TCP ${recentProbe.port} · ${recentProbe.result === 'reachable' ? '可达' : tcpStates[recentProbe.result] ?? '未知'}`
            : state.label;
          const tone = recentProbe?.result && recentProbe.result !== 'reachable' ? 'warn' : state.tone;
          return <article className="pool-server-record" key={server.id}><div className="pool-node pool-managed-node">
            <div className="min-w-0">
              {server.name && server.name !== '池节点 ' + server.ip && <strong className="block break-all">{server.name}</strong>}
              <code className="block break-all">{server.ip || '—'}</code>
              {server.port && <small className="pool-muted">SSH {server.port}</small>}
              {server.message && <p className="pool-muted">{server.message}</p>}
              {server.status === 'draining' && <small className="pool-muted">{server.earliestRetirementAt
                ? '保留规则至少至 ' + time(server.earliestRetirementAt) + '，随后等待连接释放'
                : '等待确认 DNS 已撤下'}</small>}
            </div>
            <div className="pool-server-usage min-w-0">
              {quota ? <><strong>{gb(quota.remainingBytes)}</strong><small className="pool-muted block">云商剩余{server.providerQuotaStale && ' · 数据已过期'}</small></>
                : <span className="pool-muted">暂无云商用量</span>}
            </div>
            <div className="pool-row-actions pool-server-actions justify-end">
              {server.published != null && <span className="pool-muted">{server.published ? '已加入解析'
                : server.previousAddressPublished ? '旧地址仍在解析' : '未加入解析'}</span>}
              <span className={'pool-pill ' + tone}>{label}</span>
              {server.status === 'draining' && <Button size="sm" variant="light" isDisabled={busy}
                onPress={() => void retireServer(pool,server,false)}>取消下架</Button>}
              {pool.tunnelId && ['healthy','offline','report_stale','confirming','maintenance'].includes(server.status) &&
                <Button size="sm" color="warning" variant="light" isDisabled={busy}
                  onPress={() => void retireServer(pool,server,true)}>下架</Button>}
              {server.port != null && !['installing','draining','retired'].includes(server.status) && <Button size="sm" variant="light"
                onPress={() => openServers(pool, server, server.status === 'failed' ? 'retry' : 'address')}>
                {server.status === 'failed' ? '重试' : '更换 IP'}</Button>}
            </div>
          </div><ServerDetails server={server}/></article>;
        })}
      </section>
    </>}
    <Modal isOpen={Boolean(servers || settings || installPool)} onClose={close} isDismissable={!busy} isKeyboardDismissDisabled={busy}
      size={servers || installPool ? '3xl' : 'lg'} scrollBehavior="inside">
      <ModalContent>
        {settings && <form onSubmit={save} className="flex min-h-0 flex-col">
          <ModalHeader>{settings.id ? '流量池设置' : '添加流量池'}</ModalHeader>
          <ModalBody>
            <label className="pool-field">流量池名称<input required maxLength={100} value={settings.name}
              onChange={e => setSettings({ ...settings, name: e.target.value })}/></label>
            <label className="pool-field">入口域名<input required maxLength={253} value={settings.domain} placeholder="pool.example.com"
              onChange={e => setSettings({ ...settings, domain: e.target.value, tunnelId: settingsPool?.tunnelId ?? null })}/></label>
            <label className="pool-field">优先发布入口数
              <input type="number" min={0} max={64} step={1} value={settings.preferredEntries ?? 0}
                onChange={e => setSettings({ ...settings, preferredEntries: e.target.valueAsNumber || 0 })}/>
              <small>0 发布全部健康入口。填入台数时，优先发布剩余流量较少的健康服务器。</small>
            </label>
            <label className="pool-field">隧道<select value={settings.tunnelId ?? ''} disabled={Boolean(settingsPool?.tunnelId)}
              onChange={e => setSettings({ ...settings, tunnelId: e.target.value ? Number(e.target.value) : null })}>
              <option value="">自动创建专用隧道</option>
              {settingsPool?.tunnelId && <option value={settingsPool.tunnelId}>
                {tunnels.find(tunnel => tunnel.id === settingsPool.tunnelId)?.name ?? ('隧道 #' + settingsPool.tunnelId)}</option>}
              {candidates.map(tunnel => <option key={tunnel.id} value={tunnel.id}>{tunnel.name}</option>)}
            </select>{!settingsPool?.tunnelId && <small>也可选择入口域名相同、尚未绑定流量池的直连隧道。</small>}</label>
            <label className="pool-field">Cloudflare API Token<input required={!settingsPool?.hasToken} type="password" autoComplete="new-password"
              value={settings.token} maxLength={256} placeholder={settingsPool?.hasToken ? '留空保留当前令牌' : ''}
              onChange={e => setSettings({ ...settings, token: e.target.value })}/><small>需有读取 Zone 和编辑 DNS 的权限。</small></label>
            <label className="pool-field">Zone ID（选填）<input value={settings.zoneId} maxLength={32}
              placeholder={settingsPool?.zoneId || '留空自动识别'}
              onChange={e => setSettings({ ...settings, zoneId: e.target.value })}/></label>
            {formError && <p className="pool-alert" role="alert">{formError}</p>}
          </ModalBody>
          <ModalFooter><Button variant="light" isDisabled={busy} onPress={close}>取消</Button>
            <Button color="primary" type="submit" isLoading={busy}>{settings.id ? '保存设置' : '创建并获取安装命令'}</Button></ModalFooter>
        </form>}
        {installPool && <>
          <ModalHeader>流量池安装<span className="pool-dialog-context">{installPool.name}</span></ModalHeader>
          <ModalBody>
            {enrollment ? <>
              {enrollment.command && <label className="pool-field">本池安装命令
                <textarea rows={3} className="w-full rounded-lg border border-divider bg-content1 p-2 font-mono text-xs"
                  readOnly spellCheck={false} value={enrollment.command} onFocus={event => event.currentTarget.select()}/>
                <small>把这条命令填入换机后的初始化脚本，或在各台新服务器上以 root 执行。</small>
              </label>}
              {enrollment.command && <div className="pool-row-actions">
                <Button size="sm" color="primary" onPress={() => void copyInstallation(enrollment.command)}>复制安装命令</Button>
                <Button size="sm" variant="light" isDisabled={busy} onPress={() => void saveInstallation(true)}>重置密钥</Button>
              </div>}
              <label className="pool-field">换机脚本（选填）
                <textarea rows={4} maxLength={16384} disabled={busy} spellCheck={false}
                  value={enrollment.replacementScript} onChange={e => setEnrollment({ ...enrollment, replacementScript: e.target.value })}
                  className="w-full rounded-lg border border-divider bg-content1 p-2 font-mono text-xs"/>
                <small>保存后可复制到云商的换机任务。</small>
              </label>
              {enrollment.replacementScript && <div className="pool-row-actions">
                <Button size="sm" variant="light" onPress={() => void copyInstallation(enrollment.replacementScript)}>复制换机脚本</Button>
              </div>}
            </> : !formError && <p role="status" className="pool-muted">正在读取接入设置…</p>}
            {formError && <p className="pool-alert" role="alert">{formError}</p>}
          </ModalBody>
          <ModalFooter><Button variant="light" isDisabled={busy} onPress={close}>关闭</Button>
            {enrollment && <Button color="primary" isLoading={busy} onPress={() => void saveInstallation()}>
              {enrollment.command ? '保存接入设置' : '保存并生成命令'}
            </Button>}</ModalFooter>
        </>}
        {servers && <form onSubmit={add} className="flex min-h-0 flex-col">
          <ModalHeader>{servers.mode === 'address' ? '更换服务器 IP' : servers.mode === 'retry' ? '重试安装' : '添加服务器'}<span className="pool-dialog-context">{servers.pool.name}</span></ModalHeader>
          <ModalBody>
            {servers.mode === 'address' && <p className="pool-muted">当前 IP {servers.target?.ip}。面板会核对服务器身份，再更新绑定。</p>}
            {servers.rows.map((row, index) => <fieldset className="pool-batch-server" key={row.key}>
              <legend>服务器 {index + 1}</legend>
              <div className="pool-batch-fields">
                <label className="pool-field">公网 IP<input required maxLength={45} value={row.ip} readOnly={servers.mode === 'retry'}
                  onChange={e => updateRow(row.key, 'ip', e.target.value)} placeholder="IPv4 或 IPv6"/></label>
                <label className="pool-field">SSH 端口<input required type="number" min={1} max={65535} value={row.port} readOnly={servers.mode === 'address'}
                  onChange={e => updateRow(row.key, 'port', e.target.value)}/></label>
                <label className="pool-field">SSH 用户名<input required autoComplete="off" maxLength={32} value={row.username}
                  onChange={e => updateRow(row.key, 'username', e.target.value)}/></label>
                <label className="pool-field">SSH 密码<input required type="password" autoComplete="new-password" maxLength={512}
                  value={row.password} onChange={e => updateRow(row.key, 'password', e.target.value)}/></label>
              </div>
              {servers.mode === 'add' && <details className="pool-batch-extra">
                <summary>初始流量（选填）</summary>
                <div className="pool-form-grid">
                  <label className="pool-field">已用流量（GB）<input type="number" min={0} max={9000000} step="any" value={row.used}
                    placeholder="0" onChange={e => updateRow(row.key, 'used', e.target.value)}/></label>
                  <label className="pool-field">总流量（GB）<input type="number" min={0} max={9000000} step="any" value={row.quota}
                    onChange={e => updateRow(row.key, 'quota', e.target.value)}/></label>
                </div>
              </details>}
              {row.error && <p className="pool-alert" role="alert">{row.error}</p>}
              {servers.rows.length > 1 && <Button size="sm" variant="light" isDisabled={busy} aria-label={'移除服务器 ' + (index + 1)}
                onPress={() => setServers({ ...servers, rows: servers.rows.filter(item => item.key !== row.key) })}>移除</Button>}
            </fieldset>)}
            {servers.mode === 'add' && <div><Button size="sm" variant="bordered" isDisabled={busy || servers.rows.length >= MAX_BATCH}
              onPress={() => setServers({ ...servers, rows: [...servers.rows, serverRow(nextRow.current++)] })}>再加一台</Button></div>}
            {formError && <p className="pool-alert" role="alert">{formError}</p>}
          </ModalBody>
          <ModalFooter><Button variant="light" isDisabled={busy} onPress={close}>取消</Button>
            <Button color="primary" type="submit" isLoading={busy}>{servers.mode === 'address' ? '验证并保存' : '安装 ' + servers.rows.length + ' 台'}</Button></ModalFooter>
        </form>}
      </ModalContent>
    </Modal>
  </div>;
}
