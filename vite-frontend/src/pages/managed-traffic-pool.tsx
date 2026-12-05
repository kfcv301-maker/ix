import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react';
import { Button } from '@heroui/button';
import { Modal, ModalBody, ModalContent, ModalFooter, ModalHeader } from '@heroui/modal';
import { Link } from 'react-router-dom';
import toast from 'react-hot-toast';
import { getTunnelList } from '@/api';
import {
  changePoolServerAddress, configurePool, enrollPoolServers, getConfiguredPool, listConfiguredPools,
  getPoolEnrollment, savePoolEnrollment, type ConfiguredPool, type ConfiguredPoolDetail, type ConfiguredServer, type PoolEnrollment, type PoolSettings,
} from '@/api/traffic-pools';
import { ConsoleIcon } from '@/components/console-ui';
import { JwtUtil } from '@/utils/jwt';
import { newForwardPath } from '@/utils/forward-workflow';
import { summarizePool } from '@/utils/pool-summary';
import './traffic-pools.css';

const GB = 1_000_000_000;
const MAX_BATCH = 16;
const number = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 2 });
const states: Record<string, { label: string; tone: string }> = {
  installing: { label: '安装中', tone: 'warn' },
  failed: { label: '安装失败', tone: 'offline' },
  healthy: { label: '在线', tone: '' },
  offline: { label: '离线', tone: 'offline' },
  report_stale: { label: '上报中断', tone: 'offline' },
  maintenance: { label: '已停用', tone: 'muted' },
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

function serverHealth(server: ConfiguredServer) {
  const state = states[server.status] ?? { label: '检查中', tone: 'warn' };
  const probe = server.probe;
  if (server.status === 'healthy' && probe?.reporting === false) return { label: '等待上报', tone: 'warn' };
  if (server.status !== 'healthy' || !probe?.port || !probe.result) return state;
  if (probe.result === 'reachable') return { label: `TCP ${probe.port} · 可达`, tone: '' };
  return {
    label: `TCP ${probe.port} · ${tcpStates[probe.result] ?? '待确认'}`,
    tone: 'warn',
  };
}

type PoolRead = { data?: ConfiguredPoolDetail; error?: string };

function matchingDetail(pool: ConfiguredPool, read?: PoolRead) {
  const data = read?.data;
  return data && data.pool.revision >= pool.revision ? data : undefined;
}

function serverDns(server: ConfiguredServer) {
  if (server.published) return { label: '已加入解析', tone: 'published' };
  if (server.previousAddressPublished) return { label: '旧地址仍在解析', tone: 'old-address' };
  return { label: server.published === false ? '未加入解析' : '解析待核实', tone: '' };
}

const gb = (bytes: number) => number.format(bytes / GB) + ' GB';
const time = (ms: number | null | undefined) => ms ? new Date(ms).toLocaleString('zh-CN', { hour12: false }) : '暂无';
const percent = (value: number | null | undefined) => value == null ? '—' : number.format(value) + '%';
const count = (value: number | null | undefined) => value == null ? '—' : number.format(value);
const uptime = (seconds: number) => seconds >= 86400 ? Math.floor(seconds / 86400) + ' 天 ' + Math.floor(seconds % 86400 / 3600) + ' 小时'
  : Math.floor(seconds / 3600) + ' 小时 ' + Math.floor(seconds % 3600 / 60) + ' 分钟';

function ServerDetails({ server, open, onOpenChange }: {
  server: ConfiguredServer;
  open: boolean;
  onOpenChange: (open: boolean) => void;
}) {
  const probe = server.probe;
  const monitor = server.monitor;
  const quota = server.providerQuota;
  return <details className="pool-server-details" open={open} onToggle={event => onOpenChange(event.currentTarget.open)}>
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
    token: '', revision: pool?.revision ?? 0, tunnelId: pool?.tunnelId ?? null };
}

export default function ManagedTrafficPoolPage() {
  const admin = JwtUtil.getRoleIdFromToken() === 0;
  const [pools, setPools] = useState<ConfiguredPool[] | null>(null);
  const [selected, setSelected] = useState('');
  const [details, setDetails] = useState<Record<string, PoolRead>>({});
  const [openMonitoring, setOpenMonitoring] = useState<Set<string>>(() => new Set());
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
  const detailRequests = useRef(new Map<string, { promise: Promise<void> }>());
  const listRequest = useRef(0);

  const reloadPools = useCallback(async () => {
    const request = ++listRequest.current;
    try {
      const reply = await listConfiguredPools();
      if (request !== listRequest.current) return;
      if (reply.code !== 0 || !Array.isArray(reply.data)) throw new Error(reply.msg || '无法读取流量池');
      setPools(reply.data);
      setSelected(current => reply.data.some(pool => pool.id === current) ? current : '');
      setError('');
    } catch (failure) {
      if (request === listRequest.current) setError(failure instanceof Error ? failure.message : '无法读取流量池');
    }
  }, []);

  const reloadDetail = useCallback((id: string, afterSave = false) => {
    const requests = detailRequests.current;
    const existing = requests.get(id);
    if (existing && !afterSave) return existing.promise;
    const request = { promise: Promise.resolve() };
    requests.set(id, request);
    request.promise = (async () => {
      try {
        const reply = await getConfiguredPool(id);
        if (requests.get(id) !== request) return;
        if (reply.code !== 0 || reply.data?.pool?.id !== id || !Array.isArray(reply.data.servers)) {
          throw new Error(reply.msg || '无法读取服务器');
        }
        setDetails(items => {
          const previous = items[id]?.data;
          return previous && previous.pool.revision > reply.data.pool.revision
            ? items : { ...items, [id]: { data: reply.data } };
        });
      } catch (failure) {
        if (requests.get(id) === request) setDetails(items => ({
          ...items,
          [id]: { data: items[id]?.data, error: failure instanceof Error ? failure.message : '无法读取服务器' },
        }));
      } finally {
        if (requests.get(id) === request) requests.delete(id);
      }
    })();
    return request.promise;
  }, []);

  useEffect(() => {
    if (!admin) return;
    let active = true;
    let timer: number;
    const requests = detailRequests.current;
    const refresh = async () => {
      await reloadPools();
      if (active) timer = window.setTimeout(refresh, 30000);
    };
    void refresh();
    void getTunnelList().then(reply => {
      if (reply.code === 0 && Array.isArray(reply.data)) setTunnels(reply.data);
    }).catch(() => {});
    return () => {
      active = false;
      ++listRequest.current;
      requests.clear();
      window.clearTimeout(timer);
    };
  }, [admin, reloadPools]);

  // Keep collapsed cards useful without installing another monitor or changing DNS.
  // Three workers bound API concurrency even for accounts with many pools.
  useEffect(() => {
    if (!admin || !pools?.length) return;
    let active = true;
    let index = 0;
    const refresh = async () => {
      while (active && index < pools.length) {
        await reloadDetail(pools[index++].id);
      }
    };
    void Promise.all(Array.from({ length: Math.min(3, pools.length) }, refresh));
    return () => { active = false; };
  }, [admin, pools, reloadDetail]);

  useEffect(() => {
    if (!admin || !selected) return;
    let active = true;
    let timer: number;
    const refresh = async () => {
      await reloadDetail(selected);
      if (active) timer = window.setTimeout(refresh, 5000);
    };
    void refresh();
    return () => { active = false; window.clearTimeout(timer); };
  }, [admin, selected, reloadDetail]);

  const listed = pools?.find(item => item.id === selected);
  const current = listed ? details[selected]?.data : undefined;
  const pool = listed ? matchingDetail(listed, details[selected])?.pool ?? listed : undefined;
  const detailOutdated = Boolean(current && pool && current.pool.revision < pool.revision);
  const listedSettings = pools?.find(item => item.id === settings?.id);
  const settingsPool = listedSettings ? matchingDetail(listedSettings, details[listedSettings.id])?.pool ?? listedSettings : undefined;
  const settingsOutdated = Boolean(settings && settingsPool && settingsPool.revision > settings.revision);
  const listedInstall = pools?.find(item => item.id === installPool?.id);
  const installRevision = installPool ? Math.max(installPool.revision, listedInstall?.revision ?? 0,
    details[installPool.id]?.data?.pool.revision ?? 0) : 0;
  const enrollmentOutdated = Boolean(enrollment && installRevision > enrollment.revision);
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
    if (!installPool || !enrollment || busy || enrollmentOutdated) return;
    if (rotateKey && !window.confirm('重置密钥后，已经复制的池安装命令会失效。确定重置？')) return;
    setBusy(true);
    setFormError('');
    try {
      const reply = await savePoolEnrollment({ id: installPool.id, revision: enrollment.revision,
        panelOrigin: window.location.origin, replacementScript: enrollment.replacementScript, rotateKey });
      if (reply.code !== 0) {
        void reloadPools();
        throw new Error(reply.msg || '无法保存接入设置');
      }
      setEnrollment(reply.data);
      toast.success(rotateKey ? '安装密钥已重置' : '接入设置已保存');
      void reloadPools();
      void reloadDetail(installPool.id, true);
    } catch (failure) {
      setFormError(failure instanceof Error ? failure.message : '无法保存接入设置');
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
    if (!settings || busy || settingsOutdated) return;
    setBusy(true);
    setFormError('');
    try {
      const reply = await configurePool({ ...settings, name: settings.name.trim(), domain: settings.domain.trim(),
        zoneId: settings.zoneId.trim(), token: settings.token.trim() });
      if (reply.code !== 0) {
        if (settings.id) void reloadPools();
        throw new Error(reply.msg || '保存流量池失败');
      }
      const saved = reply.data;
      setPools(items => items?.some(item => item.id === saved.id)
        ? items.map(item => item.id === saved.id ? saved : item) : [...(items ?? []), saved]);
      setSelected(saved.id);
      setSettings(null);
      toast.success(settings.id ? '流量池设置已保存' : '流量池已创建');
      if (!settings.id) void openInstall(saved);
      void reloadDetail(saved.id, true);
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
        void reloadDetail(servers.pool.id, true);
        return;
      }
      const reply = await enrollPoolServers(servers.pool.id, servers.rows.map(row => ({
        ip: row.ip.trim(), port: Number(row.port), username: row.username.trim(),
        password: row.password, panelOrigin: window.location.origin,
        usedBytes: row.used === '' ? undefined : Math.round(Number(row.used) * GB),
        quotaBytes: row.quota === '' ? undefined : Math.round(Number(row.quota) * GB),
        updateInitialTraffic: servers.mode === 'add' && (row.used !== '' || row.quota !== ''),
      })));
      if (reply.transportError) {
        void reloadDetail(servers.pool.id, true);
        throw new Error('提交结果未确认，部分服务器可能已开始安装。请先核对列表后再重试。');
      }
      if (reply.code !== 0) throw new Error(reply.msg || '提交安装失败');
      const results = new Map(reply.data.map(item => [item.index, item]));
      const pending = servers.rows.flatMap((row, index) => {
        const result = results.get(index);
        return result?.accepted ? [] : [{ ...row, password: '', error: result?.message ?? '提交结果未知，请刷新后重试' }];
      });
      const accepted = servers.rows.length - pending.length;
      if (accepted) toast.success(accepted + ' 台服务器已提交安装');
      setServers(pending.length ? { ...servers, rows: pending } : null);
      void reloadDetail(servers.pool.id, true);
    } catch (failure) {
      setFormError(failure instanceof Error ? failure.message : '提交安装失败');
    } finally {
      setBusy(false);
    }
  };

  if (!admin) return <div className="pool-page"><h1>无权访问</h1></div>;
  const rows = current?.servers ?? [];
  const currentError = details[selected]?.error;
  const currentSummary = summarizePool(current?.servers, pool?.dnsStatus ?? '');
  const isServing = (server: ConfiguredServer) => server.published === true
    && server.status === 'healthy' && server.probe?.reporting === true;
  const serving = rows.filter(isServing);
  const freshQuota = (server: ConfiguredServer) => server.providerQuota && !server.providerQuotaStale
    ? server.providerQuota : null;
  const eligibleQuota = serving.flatMap(server => {
    const quota = freshQuota(server);
    return quota?.running === true ? [quota] : [];
  });
  const previousAddressCount = rows.filter(server => server.previousAddressPublished).length;
  const pendingQuota = rows.filter(server => !isServing(server)).reduce((sum, server) => {
    const quota = freshQuota(server);
    return quota?.running === true ? sum + quota.remainingBytes : sum;
  }, 0);

  return <div className="pool-page pool-setup">
    <header className="pool-hero">
      <div className="pool-hero-title">
        <span className="pool-hero-mark" aria-hidden="true"><ConsoleIcon name="traffic-pools" size={22}/></span>
        <div><h1>流量池</h1><p className="pool-muted">每个池绑定一个域名和一条隧道，可挂载多台服务器。</p></div>
      </div>
      <Button color="primary" onPress={() => openSettings()} startContent={<ConsoleIcon name="plus"/>}>添加流量池</Button>
    </header>
    {error && <div className="pool-alert" role="status">{error}
      <Button size="sm" variant="light" onPress={() => void reloadPools()}>重试读取流量池</Button>
    </div>}
    {!pools && !error && <p className="pool-muted">正在加载流量池…</p>}
    {pools?.length === 0 && <section className="pool-card pool-empty">
      <h2>还没有流量池</h2>
      <p className="pool-muted">先设置入口域名、DNS 和隧道，再添加服务器。</p>
    </section>}
    {!!pools?.length && <div className="pool-tile-grid" aria-label="流量池列表">
      {pools.map(item => {
        const expanded = selected === item.id;
        const read = details[item.id];
        const snapshot = matchingDetail(item, read);
        const tilePool = snapshot?.pool ?? item;
        const summary = summarizePool(snapshot?.servers, tilePool.dnsStatus);
        const failed = Boolean(read?.error);
        const problemCount = snapshot?.servers.filter(server => serverHealth(server).tone === 'offline').length ?? 0;
        const detailId = 'pool-machines-' + item.id;
        return <article className={'pool-tile' + (expanded ? ' is-expanded' : '')} key={item.id}>
          <div className="pool-tile-top">
            <div className="pool-tile-title">
              <span className="pool-tile-icon"><ConsoleIcon name="traffic-pools" size={21}/></span>
              <div><h2>{tilePool.name}</h2><code>{tilePool.domain || '尚未配置域名'}</code></div>
            </div>
            <span className={'pool-dns-tag ' + (tilePool.dnsStatus === 'synced' ? 'published' : tilePool.dnsStatus === 'dns_error' ? 'failed' : '')}>
              {dnsStates[tilePool.dnsStatus] ?? '解析同步中'}
            </span>
          </div>
          <dl className="pool-tile-metrics">
            <div><dt>可用入口</dt><dd>{failed ? '—' : summary.serving ?? '—'}<small> / {snapshot ? summary.total : '—'} 台</small></dd></div>
            <div><dt>已核实可用余量</dt><dd>{!failed && summary.availableBytes != null ? number.format(summary.availableBytes / GB) : '—'}<small> GB</small></dd></div>
          </dl>
          <div className="pool-machine-rail" aria-label={tilePool.name + '入口状态'}>
            {snapshot?.servers.length ? snapshot.servers.map(server => {
              const health = serverHealth(server);
              return <span key={server.id} className={health.tone || 'ready'}
                title={`${server.name || server.ip} · ${health.label} · ${serverDns(server).label}`}/>;
            })
              : <span className="pool-muted">{snapshot ? '还没有挂载服务器' : failed ? '摘要暂时无法读取' : '正在读取服务器摘要…'}</span>}
          </div>
          <p className="pool-tile-caption">{failed ? '摘要刷新失败，展开后重试' : snapshot
            ? <>{summary.online} 台上报正常 · {summary.published == null ? '解析数量待核实' : `${summary.published} 台已加入解析`}
              {problemCount > 0 && <span className="pool-health-warning"> · {problemCount} 台异常</span>}
              {summary.unknownQuota > 0 && ` · ${summary.unknownQuota} 台余量待核实`}</>
            : '服务器与云商余量读取中'}</p>
          <div className="pool-tile-footer">
            <Button size="sm" variant="light" onPress={() => openSettings(tilePool)} startContent={<ConsoleIcon name="settings" size={15}/>}>池设置</Button>
            <Button size="sm" variant={expanded ? 'flat' : 'light'} color="primary" aria-expanded={expanded}
              aria-controls={expanded ? detailId : undefined} onPress={() => setSelected(expanded ? '' : item.id)}
              endContent={<ConsoleIcon name="chevron" size={15} className={'pool-tile-chevron' + (expanded ? ' open' : '')}/>}
              aria-label={(expanded ? '收起' : '展开') + tilePool.name + '服务器'}>{expanded ? '收起服务器' : '展开服务器'}</Button>
          </div>
          {expanded && pool && <div id={detailId} className="pool-tile-details">
            <div className="pool-tile-context"><span>隧道 {pool.tunnelId
              ? tunnels.find(tunnel => tunnel.id === pool.tunnelId)?.name ?? ('隧道 #' + pool.tunnelId)
              : '在首台服务器安装后创建'}</span></div>
            {current?.privateDns && <p className="pool-muted" role="status">
              私有 DNS {current.privateDns.alias} · {current.privateDns.state === 'synced'
                ? `${current.privateDns.addresses} 个入口已上报`
                : current.privateDns.state === 'waiting_rules' ? '等待所需转发规则启用'
                : current.privateDns.state === 'waiting_ingress' ? '等待入口就绪' : '正在核对或重试上报'}
            </p>}
      <section className="pool-expanded-body" aria-label={pool.name + '服务器列表'}>
        <div className="pool-card-head">
          <div><h2>服务器</h2>{current && <p className="pool-muted">{currentSummary.online} 台在线 / 共 {rows.length} 台
            {currentSummary.published !== null && (' · ' + currentSummary.published + ' 台已加入解析')}</p>}</div>
          <div className="pool-row-actions">
            <Button size="sm" variant="light" onPress={() => pool.hasToken && pool.domain ? openServers(pool) : openSettings(pool)}>
              SSH 添加
            </Button>
            <Button size="sm" color="primary" onPress={() => pool.hasToken && pool.domain ? void openInstall(pool) : openSettings(pool)}>
              安装命令
            </Button>
          </div>
        </div>
        {(currentError || detailOutdated) && <div className="pool-alert" role="status">
          {currentError || '设置已更新，正在读取服务器状态'}{current && ' · 下方是上次读取的结果'}
          {currentError && <Button size="sm" variant="light" onPress={() => void reloadDetail(pool.id)}>重试读取</Button>}
        </div>}
        {current && !currentError && !detailOutdated && <div className="pool-quota-summary" aria-label="流量池余量">
          <div>可用入口云商余量 <strong>{currentSummary.availableBytes != null ? gb(currentSummary.availableBytes) : '待核实'}</strong>
            <span className="pool-muted"> · {currentSummary.published !== null
              ? eligibleQuota.filter(quota => !quota.exhausted).length + ' 台有已核实余量'
                + (currentSummary.unknownQuota ? '，另有 ' + currentSummary.unknownQuota + ' 台额度待核实' : '')
              : '等待解析确认'}</span></div>
          {pendingQuota > 0 && <div className="pool-muted">其余机器已核实云商余量 {gb(pendingQuota)}</div>}
          {previousAddressCount > 0 && <div className="pool-muted">{previousAddressCount} 台机器仍有旧地址在解析</div>}
        </div>}
        {!current && !currentError && <p className="pool-muted">正在加载服务器…</p>}
        {current && !detailOutdated && rows.length === 0 && <p className="pool-muted pool-empty">复制本池安装命令，在需要挂载的服务器上用 root 执行。</p>}
        {current && pool.tunnelId && pool.probePort === 0 && rows.some(row => row.status !== 'installing' && row.status !== 'failed') &&
          <p className="pool-alert">请先为这条隧道 <Link className="text-primary underline" to={newForwardPath(pool.tunnelId)}>新建转发</Link>，端口检测通过后会自动加入解析。</p>}
        <div className="pool-machine-grid">{rows.map(server => {
          const health = serverHealth(server);
          const dns = serverDns(server);
          const quota = server.providerQuota;
          const monitoringKey = `${pool.id}:${server.id}`;
          return <article className="pool-server-record pool-machine-card" key={server.id}><div className="pool-node pool-managed-node">
            <div className="min-w-0">
              {server.name && server.name !== '池节点 ' + server.ip && <strong className="block break-all">{server.name}</strong>}
              <code className="block break-all">{server.ip || '—'}</code>
              {server.port && <small className="pool-muted">SSH {server.port}</small>}
              {server.message && <p className="pool-muted">{server.message}</p>}
            </div>
            <div className="pool-server-usage min-w-0">
              {quota ? <><strong>{gb(quota.remainingBytes)}</strong><small className="pool-muted block">云商剩余{server.providerQuotaStale && ' · 数据已过期'}</small></>
                : <span className="pool-muted">暂无云商用量</span>}
            </div>
            <div className="pool-row-actions pool-server-actions">
              <span className={'pool-pill ' + health.tone}>{health.label}</span>
              <span className={'pool-dns-tag ' + dns.tone}>{dns.label}</span>
              {server.port != null && server.status !== 'installing' && <Button size="sm" variant="light"
                onPress={() => openServers(pool, server, server.status === 'failed' ? 'retry' : 'address')}>
                {server.status === 'failed' ? '重试' : '更换 IP'}</Button>}
            </div>
          </div><ServerDetails server={server} open={openMonitoring.has(monitoringKey)} onOpenChange={open => {
            setOpenMonitoring(previous => {
              if (previous.has(monitoringKey) === open) return previous;
              const next = new Set(previous);
              if (open) next.add(monitoringKey);
              else next.delete(monitoringKey);
              return next;
            });
          }}/></article>;
        })}</div>
      </section>
          </div>}
        </article>;
      })}
    </div>}
    <Modal isOpen={Boolean(servers || settings || installPool)} onClose={close} isDismissable={!busy} isKeyboardDismissDisabled={busy}
      size={servers || installPool ? '3xl' : 'lg'} scrollBehavior="inside">
      <ModalContent>
        {settings && <form onSubmit={save} className="flex min-h-0 flex-col">
          <ModalHeader>{settings.id ? '流量池设置' : '添加流量池'}</ModalHeader>
          <ModalBody>
            <fieldset className="contents" disabled={busy}>
              <label className="pool-field">流量池名称<input required maxLength={100} value={settings.name}
                onChange={e => setSettings({ ...settings, name: e.target.value })}/></label>
              <label className="pool-field">入口域名<input required maxLength={253} value={settings.domain} placeholder="pool.example.com"
                onChange={e => setSettings({ ...settings, domain: e.target.value, tunnelId: settingsPool?.tunnelId ?? null })}/></label>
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
            </fieldset>
            {formError && <p className="pool-alert" role="alert">{formError}</p>}
            {settingsOutdated && settingsPool && <div className="pool-alert" role="status">
              流量池设置已有更新。读取最新设置后，请重新确认需要修改的内容。
              <Button type="button" size="sm" variant="light" isDisabled={busy} onPress={() => openSettings(settingsPool)}>读取最新设置</Button>
            </div>}
          </ModalBody>
          <ModalFooter><Button variant="light" isDisabled={busy} onPress={close}>取消</Button>
            <Button color="primary" type="submit" isLoading={busy} isDisabled={settingsOutdated}>
              {settings.id ? '保存设置' : '创建并获取安装命令'}
            </Button></ModalFooter>
        </form>}
        {installPool && <>
          <ModalHeader>流量池安装<span className="pool-dialog-context">{installPool.name}</span></ModalHeader>
          <ModalBody>
            {enrollment ? <>
              {enrollment.command && !enrollmentOutdated && <label className="pool-field">本池安装命令
                <textarea rows={3} className="w-full rounded-lg border border-divider bg-content1 p-2 font-mono text-xs"
                  readOnly spellCheck={false} value={enrollment.command} onFocus={event => event.currentTarget.select()}/>
                <small>把这条命令填入换机后的初始化脚本，或在各台新服务器上以 root 执行。</small>
              </label>}
              {enrollment.command && !enrollmentOutdated && <div className="pool-row-actions">
                <Button size="sm" color="primary" isDisabled={busy} onPress={() => void copyInstallation(enrollment.command)}>复制安装命令</Button>
                <Button size="sm" variant="light" isDisabled={busy} onPress={() => void saveInstallation(true)}>重置密钥</Button>
              </div>}
              <label className="pool-field">换机脚本（选填）
                <textarea rows={4} maxLength={16384} disabled={busy || enrollmentOutdated} spellCheck={false}
                  value={enrollment.replacementScript} onChange={e => setEnrollment({ ...enrollment, replacementScript: e.target.value })}
                  className="w-full rounded-lg border border-divider bg-content1 p-2 font-mono text-xs"/>
                <small>保存后可复制到云商的换机任务。</small>
              </label>
              {enrollment.replacementScript && !enrollmentOutdated && <div className="pool-row-actions">
                <Button size="sm" variant="light" isDisabled={busy} onPress={() => void copyInstallation(enrollment.replacementScript)}>复制换机脚本</Button>
              </div>}
            </> : !formError && <p role="status" className="pool-muted">正在读取接入设置…</p>}
            {formError && <p className="pool-alert" role="alert">{formError}</p>}
            {(enrollmentOutdated || (!enrollment && formError)) && <div className="pool-alert" role="status">
              {enrollmentOutdated && '接入设置已有更新，请读取最新设置后再复制或保存。'}
              <Button size="sm" variant="light" isDisabled={busy}
                onPress={() => void openInstall(listedInstall ?? installPool)}>重新读取接入设置</Button>
            </div>}
          </ModalBody>
          <ModalFooter><Button variant="light" isDisabled={busy} onPress={close}>关闭</Button>
            {enrollment && <Button color="primary" isLoading={busy} isDisabled={enrollmentOutdated} onPress={() => void saveInstallation()}>
              {enrollment.command ? '保存接入设置' : '保存并生成命令'}
            </Button>}</ModalFooter>
        </>}
        {servers && <form onSubmit={add} className="flex min-h-0 flex-col">
          <ModalHeader>{servers.mode === 'address' ? '更换服务器 IP' : servers.mode === 'retry' ? '重试安装' : '添加服务器'}<span className="pool-dialog-context">{servers.pool.name}</span></ModalHeader>
          <ModalBody>
            {servers.mode === 'address' && <p className="pool-muted">当前 IP {servers.target?.ip}。面板会核对服务器身份，再更新绑定。</p>}
            {servers.rows.map((row, index) => <fieldset className="pool-batch-server" key={row.key} disabled={busy}>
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
