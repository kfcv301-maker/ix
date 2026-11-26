export type ProxyProtocolVersion = 0 | 1 | 2 | 3;

export const PROXY_PROTOCOL_DESCRIPTION = '仅 TCP 生效。目标须支持接收 PROXY 头。v2 默认记录入口，来源兼容模式使用空目标地址，并保留客户端 IP 和端口。';

/** Older rules and exports omit the setting and keep their original TCP bytes. */
export function parseProxyProtocol(value: unknown): ProxyProtocolVersion {
  if (value === undefined || value === null) return 0;
  if (value === 0 || value === 1 || value === 2 || value === 3 || value === '0' || value === '1' || value === '2' || value === '3') {
    return Number(value) as ProxyProtocolVersion;
  }
  throw new Error('Proxy Protocol 必须为关闭、v1、v2 或 v2 来源兼容');
}

export function proxyProtocolLabel(value: unknown): string {
  const version = parseProxyProtocol(value);
  if (version === 3) return 'PROXY v2 · 来源兼容';
  return version === 0 ? '关闭' : `PROXY v${version}`;
}

/** A configured version does not establish that the destination parsed it. */
export function proxyProtocolDiagnosisNotice(value: unknown): string | null {
  if (value !== 1 && value !== 2 && value !== 3 && value !== '1' && value !== '2' && value !== '3') return null;
  return `${proxyProtocolLabel(value)} · 目标接收与真实 IP 识别未验证`;
}
