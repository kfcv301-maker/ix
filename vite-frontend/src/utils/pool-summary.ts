/** Summaries use confirmed supplier data, never substitute interface estimates. */
interface SummaryServer {
  published?: boolean | null;
  status: string;
  probe?: { reporting: boolean };
  providerQuota?: { remainingBytes: number; running?: boolean | null } | null;
  providerQuotaStale?: boolean;
}

export function summarizePool(servers: SummaryServer[] | undefined, dnsStatus: string) {
  const rows = servers ?? [];
  const dnsKnown = servers !== undefined && dnsStatus === 'synced' && rows.every(server => typeof server.published === 'boolean');
  const serving = rows.filter(server => server.published === true && server.status === 'healthy' && server.probe?.reporting === true);
  const freshQuota = (server: SummaryServer) => server.providerQuota && !server.providerQuotaStale ? server.providerQuota : null;
  const known = serving.flatMap(server => {
    const quota = freshQuota(server);
    return quota?.running === true && Number.isFinite(quota.remainingBytes) && quota.remainingBytes >= 0 ? [quota] : [];
  });
  const unknownQuota = serving.filter(server => freshQuota(server)?.running == null).length;
  return {
    total: rows.length,
    online: rows.filter(server => server.probe?.reporting === true).length,
    published: dnsKnown ? rows.filter(server => server.published === true).length : null,
    serving: dnsKnown ? serving.length : null,
    unknownQuota: dnsKnown ? unknownQuota : 0,
    availableBytes: dnsKnown && (known.length > 0 || unknownQuota === 0)
      ? known.reduce((total, quota) => total + quota.remainingBytes, 0) : null,
  };
}
