import { useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import { Button } from '@heroui/button';
import { Chip } from '@heroui/chip';
import { Modal, ModalBody, ModalContent, ModalFooter, ModalHeader } from '@heroui/modal';
import { Spinner } from '@heroui/spinner';
import { getNodeOutboundRoutes, type NodeOutboundPage, type NodeOutboundRoute } from '@/api';

const strategyLabels = {
  fifo: '主备',
  rand: '随机均衡',
  round: '轮询',
  hash: 'IP 哈希',
};

function formatBytes(value: number) {
  if (!value) return '0 B';
  const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB', 'PiB', 'EiB'];
  const index = Math.min(Math.floor(Math.log2(value) / 10), units.length - 1);
  const amount = value / 1024 ** index;
  return `${new Intl.NumberFormat('zh-CN', { maximumFractionDigits: index ? 2 : 0 }).format(amount)} ${units[index]}`;
}

function routeStatus(route: NodeOutboundRoute): { label: string; color: 'default' | 'success' | 'danger' } {
  if (route.lastDial < 0) return { label: route.protocol === 'tcp' ? '上次连接失败' : '上次打开失败', color: 'danger' };
  if (route.protocol === 'tcp' && route.lastDial > 0) return { label: '上次连通', color: 'success' };
  if (Number(route.downloadBytes) > 0) return { label: '已收到数据', color: 'success' };
  if (route.lastDial > 0) return { label: '等待收到数据', color: 'default' };
  return { label: '暂无连接记录', color: 'default' };
}

function groupRoutes(rows: NodeOutboundRoute[]) {
  const groups = new Map<string, NodeOutboundRoute[]>();
  for (const route of rows) {
    const key = `${route.service}:${route.protocol}`;
    const group = groups.get(key);
    if (group) group.push(route);
    else groups.set(key, [route]);
  }
  return [...groups.values()];
}

function OutboundDestination({ route }: { route: NodeOutboundRoute }) {
  const status = routeStatus(route);
  const uploaded = Number(route.uploadBytes);
  const downloaded = Number(route.downloadBytes);
  return <li className="rounded-xl border border-default-200 p-3">
    <div className="mb-2 flex flex-wrap items-center justify-between gap-2">
      <div className="min-w-0">
        <span className="mr-2 text-xs text-default-500" aria-label={`顺序 ${route.position}`}>#{route.position}</span>
        <code className="break-all text-sm">{route.address}</code>
      </div>
      <Chip size="sm" variant="flat" color={status.color}>{status.label}</Chip>
    </div>
    <dl className="grid grid-cols-2 gap-2 text-sm sm:grid-cols-4">
      <div><dt className="text-xs text-default-500">累计</dt><dd className="font-semibold tabular-nums">{formatBytes(uploaded + downloaded)}</dd></div>
      <div><dt className="text-xs text-default-500">上传</dt><dd className="tabular-nums">{formatBytes(uploaded)}</dd></div>
      <div><dt className="text-xs text-default-500">下载</dt><dd className="tabular-nums">{formatBytes(downloaded)}</dd></div>
      <div><dt className="text-xs text-default-500">当前连接</dt><dd className="tabular-nums">{route.active.toLocaleString('zh-CN')}</dd></div>
    </dl>
    {route.lastDial !== 0 && <div className="mt-2 text-xs text-default-500">
      最近拨号 {new Date(Math.abs(route.lastDial)).toLocaleString('zh-CN', { hour12: false })}
    </div>}
  </li>;
}

export function NodeOutboundRoutesModal({ node, onClose }: { node: { id: number; name: string }; onClose: () => void }) {
  const [offsets, setOffsets] = useState([0]);
  const [refresh, setRefresh] = useState(0);
  const [page, setPage] = useState<NodeOutboundPage | null>(null);
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(true);
  const offset = offsets[offsets.length - 1];

  useEffect(() => {
    let current = true;
    setLoading(true);
    setError('');
    getNodeOutboundRoutes(node.id, offset).then(response => {
      if (!current) return;
      if (response.code !== 0 || !response.data) {
        setPage(null);
        setError(response.msg || '暂时无法获取出站路由');
        return;
      }
      setPage(response.data);
    }).catch(() => {
      if (current) {
        setPage(null);
        setError('暂时无法获取出站路由');
      }
    }).finally(() => {
      if (current) setLoading(false);
    });
    return () => { current = false; };
  }, [node.id, offset, refresh]);

  const next = page?.nextOffset;
  return <Modal isOpen onClose={onClose} placement="center" scrollBehavior="inside" size="2xl">
    <ModalContent>
      <ModalHeader>{node.name} · 出站路由</ModalHeader>
      <ModalBody>
        <p className="text-sm text-default-500">按转发规则和目标地址统计。本次服务运行累计，服务重建或 Agent 重启后重新计数。连接状态取自实际转发。</p>
        {loading ? <div role="status" className="flex items-center gap-2 py-6 text-sm"><Spinner size="sm" />正在读取出站路由</div>
          : error ? <p role="status" className="rounded-xl bg-default-100 p-4 text-sm">{error}</p>
          : !page?.routes.length ? <p className="rounded-xl bg-default-100 p-4 text-sm">
            {offset ? '这页已无出站记录，可以返回上一页。' : '该节点当前没有直接拨号到目标的转发。经隧道转发的目标请到出口节点查看。'}
          </p> : groupRoutes(page.routes).map(group => {
            const route = group[0];
            const protocol = `${route.protocol.toUpperCase()}${route.service.endsWith('_tls') ? ' · 隧道出口' : ''}`;
            return <section className="mb-2" key={`${route.service}:${route.protocol}`}>
              <div className="mb-2 flex flex-wrap items-center justify-between gap-2">
                <div className="min-w-0">
                  <h3 className="break-words font-semibold">{route.forwardName || `规则 #${route.forwardId}`}</h3>
                  <p className="text-xs text-default-500">{protocol} · {strategyLabels[route.strategy]}</p>
                </div>
                {route.editable && <Button as={Link} to={`/forward?editForwardId=${route.forwardId}`} size="sm" variant="light" color="primary" onPress={onClose}>编辑目标和策略</Button>}
              </div>
              <ul className="space-y-2">{group.map(item => <OutboundDestination key={item.position} route={item} />)}</ul>
            </section>;
          })}
      </ModalBody>
      <ModalFooter className="flex-wrap justify-between">
        <div className="flex items-center gap-2">
          {(offsets.length > 1 || next !== undefined) && <>
            <Button size="sm" variant="flat" isDisabled={loading || offsets.length === 1} onPress={() => setOffsets(previous => previous.slice(0, -1))}>上一页</Button>
            <Button size="sm" variant="flat" isDisabled={loading || next === undefined} onPress={() => {
              if (next !== undefined) setOffsets(previous => [...previous, next]);
            }}>下一页</Button>
          </>}
        </div>
        <div className="flex gap-2">
          <Button size="sm" variant="light" isDisabled={loading} onPress={() => setRefresh(value => value + 1)}>刷新</Button>
          <Button size="sm" color="primary" onPress={onClose}>关闭</Button>
        </div>
      </ModalFooter>
    </ModalContent>
  </Modal>;
}
