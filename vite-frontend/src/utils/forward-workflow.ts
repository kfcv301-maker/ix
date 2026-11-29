export const CREATE_FORWARD_TUNNEL = 'newTunnelId';

export function newForwardPath(tunnelId: number): string {
  return '/forward?' + new URLSearchParams({ [CREATE_FORWARD_TUNNEL]: String(tunnelId) });
}

export function forwardStatusDisplay(
  status: number,
  syncError?: string,
  targetSync?: { completed: number; total: number },
) {
  if (status === 1 && targetSync) {
    const progress = targetSync.completed > 0 ? '部分入口已更新' : '等待入口同步';
    return { color: 'warning', text: progress + ' · ' + targetSync.completed + '/' + targetSync.total } as const;
  }
  switch (status) {
    case 1: return { color: 'success', text: '正常' } as const;
    case 0: return { color: 'warning', text: '已暂停' } as const;
    case -1: return { color: 'danger', text: '异常' } as const;
    case 2:
    case 3: {
      const offline = /节点(?:未连接|不在线|已离线)/.test(syncError ?? '');
      const action = status === 3 ? '等待清理' : '等待节点确认';
      return { color: 'warning', text: offline ? `节点离线 · ${action}` : action } as const;
    }
    default: return { color: 'default', text: '未知' } as const;
  }
}

export function forwardPollDelay(elapsedMs: number) {
  return elapsedMs < 60_000 ? 8_000 : 60_000;
}
