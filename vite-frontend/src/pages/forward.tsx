import { useState, useEffect, useRef } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { Card, CardBody, CardHeader } from "@heroui/card";
import { Button } from "@heroui/button";
import { Dropdown, DropdownTrigger, DropdownMenu, DropdownItem } from '@heroui/dropdown';
import { ConsoleIcon, ConsoleStats, ConsoleSearch, ConsoleEmpty } from '@/components/console-ui';
import { Input } from "@heroui/input";
import { Textarea } from "@heroui/input";
import { Select, SelectItem } from "@heroui/select";
import { Modal, ModalContent, ModalHeader, ModalBody, ModalFooter } from "@heroui/modal";
import { Chip } from "@heroui/chip";
import { Spinner } from "@heroui/spinner";
import { Switch } from "@heroui/switch";
import { Alert } from "@heroui/alert";
import { Accordion, AccordionItem } from "@heroui/accordion";
import toast from 'react-hot-toast';
import {
  DndContext,
  closestCenter,
  KeyboardSensor,
  PointerSensor,
  useSensor,
  useSensors,
  DragEndEvent,
} from '@dnd-kit/core';
import {
  arrayMove,
  SortableContext,
  sortableKeyboardCoordinates,
  rectSortingStrategy,
} from '@dnd-kit/sortable';
import {
  useSortable,
} from '@dnd-kit/sortable';
import { CSS } from '@dnd-kit/utilities';


import { 
  createForward, 
  getForwardList, 
  updateForward, 
  deleteForward,
  forceDeleteForward,
  userTunnel, 
  pauseForwardService,
  resumeForwardService,
  diagnoseForward,
  updateForwardOrder,
  getVpsHosts
} from "@/api";
import { JwtUtil } from "@/utils/jwt";
import { isSelfRegisteredCustomer } from "@/utils/auth";
import { CREATE_FORWARD_TUNNEL, forwardPollDelay, forwardStatusDisplay } from "@/utils/forward-workflow";
import { assignedEntryAddress, UNASSIGNED_ENTRY_ADDRESS, type EntryAddressMode } from '@/utils/entry-address';
import { useTunnelDiagnosis } from '@/hooks/use-tunnel-diagnosis';
import { diagnosisProgressText, TCP_DIAGNOSIS_NOTICE } from '@/utils/tunnel-diagnosis';
import { parseProxyProtocol, proxyProtocolLabel, proxyProtocolDiagnosisNotice, PROXY_PROTOCOL_DESCRIPTION, type ProxyProtocolVersion } from '@/utils/forward-proxy-protocol';
import { createForwardExport, parseForwardImport, parseForwardInterface, selectForwardExportRecords, type ForwardExportScope } from '@/utils/forward-export';
import { createForwardRequestCache } from '@/utils/forward-create-request';
import {
  bulkForwardFieldLabels, planBulkForwardUpdates, executeBulkForwardUpdates,
  type BulkForwardField, type BulkForwardPatch, type BulkForwardPlanEntry, type BulkForwardResult,
} from "@/utils/forward-bulk";

interface Forward {
  id: number;
  name: string;
  tunnelId: number;
  tunnelName: string;
  inIp: string;
  inPort: number;
  remoteAddr: string;
  interfaceName?: string;
  strategy: string;
  proxyProtocol?: number;
  status: number;
  inFlow: number;
  outFlow: number;
  serviceRunning: boolean;
  createdTime: string;
  userName?: string;
  userId?: number;
  vpsHostId?: number;
  vpsHostName?: string;
  vpsHostOrigin?: 'USER' | 'ADMIN';
  vpsHostStatus?: number;
  /** User-specific ingress domain supplied by the forward query. */
  entryDomain?: string;
  entryAddressMode?: EntryAddressMode;
  inx?: number;
  syncOperation?: 'pause' | 'resume' | 'delete' | 'retarget';
  syncState?: 'syncing' | 'partial';
  syncError?: string;
  syncCompleted?: number;
  syncTotal?: number;
}

interface Tunnel {
  id: number;
  name: string;
  /** Effective address returned for the current user, or the raw address for admins. */
  ip?: string;
  entryAddressMode?: EntryAddressMode;
  entryDomain?: string;
  inNodePortSta?: number;
  inNodePortEnd?: number;
}

interface ForwardForm {
  id?: number;
  userId?: number;
  name: string;
  tunnelId: number | null;
  inPort: number | null;
  remoteAddr: string;
  vpsHostId: number | null;
  clearVpsHost: boolean;
  vpsHostName?: string;
  vpsHostOrigin?: 'USER' | 'ADMIN';
  interfaceName?: string;
  strategy: string;
  proxyProtocol: ProxyProtocolVersion;
}

interface VpsHost {
  id: number;
  name: string;
  host: string;
  origin: 'USER' | 'ADMIN';
  ownerUserName?: string;
  assignedUserName?: string;
  canOperate: boolean;
}

interface AddressItem {
  id: number;
  address: string;
  copying: boolean;
}

interface DiagnosisResult {
  forwardName: string;
  proxyProtocol?: number;
  timestamp: number;
  results: Array<{
    success: boolean;
    description: string;
    nodeName: string;
    nodeId: string;
    targetIp: string;
    targetPort?: number;
    message?: string;
    averageTime?: number;
    packetLoss?: number;
  }>;
}

// 添加分组接口
interface UserGroup {
  userId: number | null;
  userName: string;
  tunnelGroups: TunnelGroup[];
}

interface TunnelGroup {
  tunnelId: number;
  tunnelName: string;
  forwards: Forward[];
}

const formatVpsTargetAddress = (host: VpsHost) => {
  const address = host.host.trim();
  if (!address) return '';
  return address.includes(':') && !address.startsWith('[') ? `[${address}]:` : `${address}:`;
};

const vpsOriginLabel = (origin?: VpsHost['origin']) => origin === 'ADMIN' ? '管理员托管' : '用户托管';

export default function ForwardPage() {
  const location = useLocation();
  const navigate = useNavigate();
  const [loading, setLoading] = useState(true);
  const [forwards, setForwards] = useState<Forward[]>([]);
  const [forwardReadError, setForwardReadError] = useState(false);
  const [tunnels, setTunnels] = useState<Tunnel[]>([]);
  const [tunnelReadError, setTunnelReadError] = useState(false);
  const [vpsHosts, setVpsHosts] = useState<VpsHost[]>([]);
  const handledLaunchRef = useRef<string | null>(null);
  const fullReadSequence = useRef(0);
  const activeFullRead = useRef(false);
  
  // 检测是否为移动端
  const [isMobile, setIsMobile] = useState(false);
  
  useEffect(() => {
    const checkMobile = () => {
      setIsMobile(window.innerWidth < 768);
    };
    
    checkMobile();
    window.addEventListener('resize', checkMobile);
    
    return () => window.removeEventListener('resize', checkMobile);
  }, []);
  
  // 管理员通常需要平铺浏览；普通用户默认按隧道浏览，方便从具体隧道发起一键 PING。
  const [viewMode, setViewMode] = useState<'grouped' | 'direct'>(() => {
    try {
      const savedMode = localStorage.getItem('forward-view-mode');
      if (savedMode === 'grouped' || savedMode === 'direct') return savedMode;
      return JwtUtil.getRoleIdFromToken() === 0 ? 'direct' : 'grouped';
    } catch {
      return JwtUtil.getRoleIdFromToken() === 0 ? 'direct' : 'grouped';
    }
  });
  const [adminOnlyMyForwards, setAdminOnlyMyForwards] = useState(() => {
    try {
      return localStorage.getItem('forward-admin-only-mine') === 'true';
    } catch {
      return false;
    }
  });
  
  const [forwardSearch, setForwardSearch] = useState('');
  const [tunnelFilter, setTunnelFilter] = useState('all');
  const [statusFilter, setStatusFilter] = useState('all');
  const [listPresentation, setListPresentation] = useState<'table' | 'cards'>(() => {
    try { return localStorage.getItem('forward-presentation') === 'cards' ? 'cards' : 'table'; } catch { return 'table'; }
  });
  const [tablePage, setTablePage] = useState(1);
  const [tablePageSize, setTablePageSize] = useState(20);
  useEffect(() => { setTablePage(1); }, [forwardSearch, tunnelFilter, statusFilter, viewMode, adminOnlyMyForwards, tablePageSize]);
  const clearFilters = () => { setForwardSearch(''); setTunnelFilter('all'); setStatusFilter('all'); };

  // 拖拽排序相关状态
  const [forwardOrder, setForwardOrder] = useState<number[]>([]);
  
  // 模态框状态
  const [modalOpen, setModalOpen] = useState(false);
  const [deleteModalOpen, setDeleteModalOpen] = useState(false);
  const [addressModalOpen, setAddressModalOpen] = useState(false);
  const [diagnosisModalOpen, setDiagnosisModalOpen] = useState(false);
  const [isEdit, setIsEdit] = useState(false);
  const [submitLoading, setSubmitLoading] = useState(false);
  const submitBusyRef = useRef(false);
  const createRequests = useRef(createForwardRequestCache());
  const importRequests = useRef(createForwardRequestCache());
  const importBusyRef = useRef(false);
  const [deleteLoading, setDeleteLoading] = useState(false);
  const [operatingForwardIds, setOperatingForwardIds] = useState<Set<number>>(() => new Set());
  const [diagnosisLoading, setDiagnosisLoading] = useState(false);
  const [forwardToDelete, setForwardToDelete] = useState<Forward | null>(null);
  const [currentDiagnosisForward, setCurrentDiagnosisForward] = useState<Forward | null>(null);
  const [diagnosisResult, setDiagnosisResult] = useState<DiagnosisResult | null>(null);
  const [tunnelPingModalOpen, setTunnelPingModalOpen] = useState(false);
  const tunnelDiagnosis = useTunnelDiagnosis();
  const { loading: tunnelPingLoading, summary: tunnelPingSummary } = tunnelDiagnosis;
  const [addressModalTitle, setAddressModalTitle] = useState('');
  const [addressList, setAddressList] = useState<AddressItem[]>([]);
  
  // 导出相关状态
  const [exportModalOpen, setExportModalOpen] = useState(false);
  const [exportData, setExportData] = useState('');
  const [exportLoading, setExportLoading] = useState(false);
  const [selectedTunnelForExport, setSelectedTunnelForExport] = useState<number | null>(null);
  const [exportScope, setExportScope] = useState<ForwardExportScope>('tunnel');
  const [exportedCount, setExportedCount] = useState(0);
  useEffect(() => {
    setExportData('');
    setExportedCount(0);
  }, [selectedTunnelForExport, exportScope, forwardSearch, tunnelFilter, statusFilter, viewMode, adminOnlyMyForwards]);
  
  // 导入相关状态
  const [importModalOpen, setImportModalOpen] = useState(false);
  const [importData, setImportData] = useState('');
  const [importLoading, setImportLoading] = useState(false);
  const [selectedTunnelForImport, setSelectedTunnelForImport] = useState<number | null>(null);
  const [importResults, setImportResults] = useState<Array<{
    line: string;
    success: boolean;
    message: string;
    forwardName?: string;
  }>>([]);
  
  // 表单状态
  const [form, setForm] = useState<ForwardForm>({
    name: '',
    tunnelId: null,
    inPort: null,
    remoteAddr: '',
    vpsHostId: null,
    clearVpsHost: false,
    interfaceName: '',
    strategy: 'fifo',
    proxyProtocol: 0
  });
  
  // 表单验证错误
  const [errors, setErrors] = useState<{[key: string]: string}>({});
  const [selectedTunnel, setSelectedTunnel] = useState<Tunnel | null>(null);
  const [bulkSelectionMode, setBulkSelectionMode] = useState(false);
  const [bulkSelectedIds, setBulkSelectedIds] = useState<Set<number>>(() => new Set());
  const [bulkModalOpen, setBulkModalOpen] = useState(false);
  const [bulkFields, setBulkFields] = useState<Record<BulkForwardField, boolean>>({ remoteAddr: false, interfaceName: false, strategy: false, proxyProtocol: false });
  const [bulkValues, setBulkValues] = useState<Record<BulkForwardField, string>>({ remoteAddr: '', interfaceName: '', strategy: 'fifo', proxyProtocol: '0' });
  const [bulkPlan, setBulkPlan] = useState<BulkForwardPlanEntry[]>([]);
  const [bulkResults, setBulkResults] = useState<Record<number, BulkForwardResult>>({});
  const [bulkPreviewLoading, setBulkPreviewLoading] = useState(false);
  const [bulkApplying, setBulkApplying] = useState(false);
  const bulkBusyRef = useRef(false);

  const isAdministrator = JwtUtil.getRoleIdFromToken() === 0;
  const customer = isSelfRegisteredCustomer();
  useEffect(() => {
    const userId = JwtUtil.getUserIdFromToken();
    const visibleIds = new Set(forwards.filter(forward =>
      viewMode !== 'direct' || (isAdministrator && !adminOnlyMyForwards) || forward.userId === userId,
    ).map(forward => forward.id));
    setBulkSelectedIds(previous => new Set([...previous].filter(id => visibleIds.has(id))));
  }, [forwards, viewMode, adminOnlyMyForwards, isAdministrator]);

  const invalidateBulkPreview = () => { setBulkPlan([]); setBulkResults({}); };
  const setBulkField = (field: BulkForwardField, enabled: boolean) => {
    setBulkFields(previous => ({ ...previous, [field]: enabled }));
    invalidateBulkPreview();
  };
  const setBulkValue = (field: BulkForwardField, value: string) => {
    setBulkValues(previous => ({ ...previous, [field]: value }));
    invalidateBulkPreview();
  };
  const bulkAccess = () => ({ isAdministrator, currentUserId: JwtUtil.getUserIdFromToken() });
  const readBulkForwards = async (): Promise<Forward[]> => {
    const response = await getForwardList();
    if (response.code !== 0 || !Array.isArray(response.data)) throw new Error(response.msg || '读取最新规则失败');
    return response.data;
  };
  const previewBulkChanges = async () => {
    if (bulkBusyRef.current) return;
    bulkBusyRef.current = true;
    setBulkPreviewLoading(true);
    invalidateBulkPreview();
    try {
      const patch: BulkForwardPatch = {};
      for (const field of Object.keys(bulkFields) as BulkForwardField[]) {
        if (bulkFields[field]) patch[field] = bulkValues[field];
      }
      const latest = await readBulkForwards();
      setBulkPlan(planBulkForwardUpdates(latest, bulkSelectedIds, patch, bulkAccess()));
    } catch (error) {
      toast.error(error instanceof Error ? error.message : '预览失败');
    } finally { bulkBusyRef.current = false; setBulkPreviewLoading(false); }
  };
  const applyBulkChanges = async (onlyId?: number) => {
    if (bulkBusyRef.current) return;
    const entries = bulkPlan.filter(entry => entry.state === 'ready' &&
      (onlyId !== undefined ? entry.id === onlyId && bulkResults[entry.id]?.state === 'failed' : !bulkResults[entry.id]));
    if (entries.length === 0) return;
    bulkBusyRef.current = true;
    setBulkApplying(true);
    try {
      await executeBulkForwardUpdates(entries, bulkAccess(), { list: readBulkForwards, update: updateForward }, result => {
        setBulkResults(previous => ({ ...previous, [result.id]: result }));
      });
      await loadData(false);
    } finally { bulkBusyRef.current = false; setBulkApplying(false); }
  };
  const selectedVpsHost = form.vpsHostId === null
    ? undefined
    : vpsHosts.find((host) => host.id === form.vpsHostId);
  const vpsOptions: VpsHost[] = [{
    id: 0,
    name: '不关联托管 VPS',
    host: '',
    origin: 'USER',
    canOperate: true,
  }, ...(form.vpsHostId !== null && !selectedVpsHost
    ? [...vpsHosts, {
      id: form.vpsHostId,
      name: form.vpsHostName ? `${form.vpsHostName}（历史关联）` : '已移除 VPS（历史关联）',
      host: '',
      origin: form.vpsHostOrigin || 'USER',
      canOperate: false,
    }]
    : vpsHosts)];

  const getDirectVisibleForwards = (source: Forward[]) => {
    const currentUserId = JwtUtil.getUserIdFromToken();
    const needsOwnerFilter = !isAdministrator || adminOnlyMyForwards;
    if (needsOwnerFilter && currentUserId !== null) {
      return source.filter(forward => forward.userId === currentUserId);
    }
    return source;
  };

  /**
   * The forward query resolves the owner-specific ingress assignment, so the
   * administrator sees the same domain assigned to that particular owner.
   */
  const getForwardEntryAddress = (forward: Forward): string => {
    return assignedEntryAddress(forward, isAdministrator);
  };

  useEffect(() => {
    loadData();
  }, []);

  const pendingCount = forwards.filter(forward => forward.syncOperation === 'retarget' || forward.status === 2 || forward.status === 3).length;
  const hasPending = pendingCount > 0;

  useEffect(() => {
    if (!hasPending) return;
    let disposed = false;
    let inFlight = false;
    let timer: number | undefined;
    const started = Date.now();
    const schedule = () => {
      if (!disposed && document.visibilityState === 'visible') {
        timer = window.setTimeout(refresh, forwardPollDelay(Date.now() - started));
      }
    };
    const refresh = async () => {
      if (disposed || inFlight || document.visibilityState !== 'visible') return;
      if (activeFullRead.current) { schedule(); return; }
      inFlight = true;
      const sequence = fullReadSequence.current;
      try {
        const response = await getForwardList();
        if (disposed || fullReadSequence.current !== sequence) return;
        const ok = response.code === 0 && Array.isArray(response.data);
        setForwardReadError(!ok);
        if (ok) {
          setForwards(response.data.map((forward: Forward) => ({ ...forward, serviceRunning: forward.status === 1 })));
        }
      } catch {
        if (!disposed && fullReadSequence.current === sequence) setForwardReadError(true);
      } finally {
        inFlight = false;
        schedule();
      }
    };
    const onVisibility = () => {
      window.clearTimeout(timer);
      if (document.visibilityState === 'visible') void refresh();
    };
    schedule();
    document.addEventListener('visibilitychange', onVisibility);
    return () => {
      disposed = true;
      window.clearTimeout(timer);
      document.removeEventListener('visibilitychange', onVisibility);
    };
  }, [hasPending]);

  // 切换显示模式并保存到localStorage
  const handleViewModeChange = () => {
    const newMode = viewMode === 'grouped' ? 'direct' : 'grouped';
    setViewMode(newMode);
    try {
      localStorage.setItem('forward-view-mode', newMode);
      
      // 切换到直接显示模式时，初始化拖拽排序顺序
      if (newMode === 'direct') {
        // Drag ordering always uses precisely the records currently visible in
        // flat view: all records for an admin, or their own records after the
        // explicit “只看我的” filter is enabled.
        const userForwards = getDirectVisibleForwards(forwards);
        
        // 检查数据库中是否有排序信息
        const hasDbOrdering = userForwards.some((f: Forward) => f.inx !== undefined && f.inx !== 0);
        
        if (hasDbOrdering) {
          // 使用数据库中的排序信息
          const dbOrder = userForwards
            .sort((a: Forward, b: Forward) => (a.inx ?? 0) - (b.inx ?? 0))
            .map((f: Forward) => f.id);
          setForwardOrder(dbOrder);
          
          // 同步到localStorage
          try {
            localStorage.setItem('forward-order', JSON.stringify(dbOrder));
          } catch (error) {
            console.warn('无法保存排序到localStorage:', error);
          }
        } else {
          // 使用本地存储的顺序
          const savedOrder = localStorage.getItem('forward-order');
          if (savedOrder) {
            try {
              const orderIds = JSON.parse(savedOrder);
              const validOrder = orderIds.filter((id: number) => 
                userForwards.some((f: Forward) => f.id === id)
              );
              userForwards.forEach((forward: Forward) => {
                if (!validOrder.includes(forward.id)) {
                  validOrder.push(forward.id);
                }
              });
              setForwardOrder(validOrder);
            } catch {
              setForwardOrder(userForwards.map((f: Forward) => f.id));
            }
          } else {
            setForwardOrder(userForwards.map((f: Forward) => f.id));
          }
        }
      }
    } catch (error) {
      console.warn('无法保存显示模式到localStorage:', error);
    }
  };

  // 加载所有数据
  const loadData = async (lod = true) => {
    const sequence = ++fullReadSequence.current;
    activeFullRead.current = true;
    if (lod) setLoading(true);
    try {
      const [forwardsRes, tunnelsRes, vpsHostsRes] = await Promise.all([
        getForwardList(),
        userTunnel(),
        customer ? Promise.resolve({ code: 0, data: [], msg: '' }) : getVpsHosts()
      ]);
      if (sequence !== fullReadSequence.current) return;
      
      if (forwardsRes.code === 0 && Array.isArray(forwardsRes.data)) {
        const forwardsData = forwardsRes.data.map((forward: Forward) => ({
          ...forward,
          serviceRunning: forward.status === 1
        }));
        setForwards(forwardsData);
        setForwardReadError(false);
        
        // 初始化拖拽排序顺序
        if (viewMode === 'direct') {
          const userForwards = getDirectVisibleForwards(forwardsData);
          
          // 检查数据库中是否有排序信息
          const hasDbOrdering = userForwards.some((f: Forward) => f.inx !== undefined && f.inx !== 0);
          
          if (hasDbOrdering) {
            // 使用数据库中的排序信息
            const dbOrder = userForwards
              .sort((a: Forward, b: Forward) => (a.inx ?? 0) - (b.inx ?? 0))
              .map((f: Forward) => f.id);
            setForwardOrder(dbOrder);
            
            // 同步到localStorage
            try {
              localStorage.setItem('forward-order', JSON.stringify(dbOrder));
            } catch (error) {
              console.warn('无法保存排序到localStorage:', error);
            }
          } else {
            // 使用本地存储的顺序
            const savedOrder = localStorage.getItem('forward-order');
            if (savedOrder) {
              try {
                const orderIds = JSON.parse(savedOrder);
                // 验证保存的顺序是否仍然有效（只包含当前用户的转发）
                const validOrder = orderIds.filter((id: number) => 
                  userForwards.some((f: Forward) => f.id === id)
                );
                // 添加新的转发ID（如果存在）
                userForwards.forEach((forward: Forward) => {
                  if (!validOrder.includes(forward.id)) {
                    validOrder.push(forward.id);
                  }
                });
                setForwardOrder(validOrder);
              } catch {
                setForwardOrder(userForwards.map((f: Forward) => f.id));
              }
            } else {
              setForwardOrder(userForwards.map((f: Forward) => f.id));
            }
          }
        }
      } else {
        setForwardReadError(true);
        toast.error(forwardsRes.msg || '获取转发列表失败');
      }
      
      if (tunnelsRes.code === 0 && Array.isArray(tunnelsRes.data)) {
        setTunnels(tunnelsRes.data);
        setTunnelReadError(false);
      } else {
        setTunnelReadError(true);
        console.warn('获取隧道列表失败:', tunnelsRes.msg);
      }

      if (vpsHostsRes.code === 0) {
        setVpsHosts(Array.isArray(vpsHostsRes.data) ? vpsHostsRes.data : []);
      } else {
        console.warn('获取 VPS 列表失败:', vpsHostsRes.msg);
      }
    } catch (error) {
      if (sequence !== fullReadSequence.current) return;
      setForwardReadError(true);
      setTunnelReadError(true);
      console.error('加载数据失败:', error);
      toast.error('加载数据失败');
    } finally {
      if (sequence === fullReadSequence.current) {
        activeFullRead.current = false;
        setLoading(false);
      }
    }
  };

  // 按用户和隧道分组转发数据
  const groupForwardsByUserAndTunnel = (applyFilters = true): UserGroup[] => {
    const userMap = new Map<string, UserGroup>();
    
    // 获取排序后的转发列表
    const sortedForwards = getSortedForwards(applyFilters);
    
    sortedForwards.forEach(forward => {
      const userKey = forward.userId ? forward.userId.toString() : 'unknown';
      const userName = forward.userName || '未知用户';
      
      if (!userMap.has(userKey)) {
        userMap.set(userKey, {
          userId: forward.userId || null,
          userName,
          tunnelGroups: []
        });
      }
      
      const userGroup = userMap.get(userKey)!;
      let tunnelGroup = userGroup.tunnelGroups.find(tg => tg.tunnelId === forward.tunnelId);
      
      if (!tunnelGroup) {
        tunnelGroup = {
          tunnelId: forward.tunnelId,
          tunnelName: forward.tunnelName,
          forwards: []
        };
        userGroup.tunnelGroups.push(tunnelGroup);
      }
      
      tunnelGroup.forwards.push(forward);
    });
    
    // 排序：先按用户名，再按隧道名
    const result = Array.from(userMap.values());
    result.sort((a, b) => a.userName.localeCompare(b.userName));
    result.forEach(userGroup => {
      userGroup.tunnelGroups.sort((a, b) => a.tunnelName.localeCompare(b.tunnelName));
    });
    
    return result;
  };

  // 表单验证
  const validateForm = (): boolean => {
    const newErrors: {[key: string]: string} = {};
    
    if (!form.name.trim()) {
      newErrors.name = '请输入转发名称';
    } else if (form.name.length < 2 || form.name.length > 50) {
      newErrors.name = '转发名称长度应在2-50个字符之间';
    }
    
    if (!form.tunnelId) {
      newErrors.tunnelId = '请选择关联隧道';
    }
    
    if (!form.remoteAddr.trim()) {
      newErrors.remoteAddr = '请输入远程地址';
    } else {
      // 验证地址格式
      const addresses = form.remoteAddr.split('\n').map(addr => addr.trim()).filter(addr => addr);
      const ipv4Pattern = /^(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\.(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\.(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\.(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?):\d+$/;
      const ipv6FullPattern = /^\[((([0-9a-fA-F]{1,4}:){7}([0-9a-fA-F]{1,4}|:))|(([0-9a-fA-F]{1,4}:){6}(:[0-9a-fA-F]{1,4}|((25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3})|:))|(([0-9a-fA-F]{1,4}:){5}(((:[0-9a-fA-F]{1,4}){1,2})|:((25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3})|:))|(([0-9a-fA-F]{1,4}:){4}(((:[0-9a-fA-F]{1,4}){1,3})|((:[0-9a-fA-F]{1,4})?:((25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}))|:))|(([0-9a-fA-F]{1,4}:){3}(((:[0-9a-fA-F]{1,4}){1,4})|((:[0-9a-fA-F]{1,4}){0,2}:((25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}))|:))|(([0-9a-fA-F]{1,4}:){2}(((:[0-9a-fA-F]{1,4}){1,5})|((:[0-9a-fA-F]{1,4}){0,3}:((25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}))|:))|(([0-9a-fA-F]{1,4}:){1}(((:[0-9a-fA-F]{1,4}){1,6})|((:[0-9a-fA-F]{1,4}){0,4}:((25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}))|:))|(:(((:[0-9a-fA-F]{1,4}){1,7})|((:[0-9a-fA-F]{1,4}){0,5}:((25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}))|:)))\]:\d+$/;
      const domainPattern = /^[a-zA-Z0-9]([a-zA-Z0-9\-]{0,61}[a-zA-Z0-9])?(\.[a-zA-Z0-9]([a-zA-Z0-9\-]{0,61}[a-zA-Z0-9])?)*:\d+$/;
      
      for (let i = 0; i < addresses.length; i++) {
        const addr = addresses[i];
        if (!ipv4Pattern.test(addr) && !ipv6FullPattern.test(addr) && !domainPattern.test(addr)) {
          newErrors.remoteAddr = `第${i + 1}行地址格式错误`;
          break;
        }
      }
    }
    
    if (form.inPort !== null && (form.inPort < 1 || form.inPort > 65535)) {
      newErrors.inPort = '端口号必须在1-65535之间';
    }
    
    if (selectedTunnel && selectedTunnel.inNodePortSta && selectedTunnel.inNodePortEnd && form.inPort) {
      if (form.inPort < selectedTunnel.inNodePortSta || form.inPort > selectedTunnel.inNodePortEnd) {
        newErrors.inPort = `端口号必须在${selectedTunnel.inNodePortSta}-${selectedTunnel.inNodePortEnd}范围内`;
      }
    }
    
    setErrors(newErrors);
    return Object.keys(newErrors).length === 0;
  };

  // 新增转发
  const handleAdd = (sourceHost?: VpsHost, requestedTunnel?: Tunnel) => {
    const initialTunnel = requestedTunnel ?? (tunnels.length === 1 ? tunnels[0] : null);
    setIsEdit(false);
    setForm({
      name: '',
      tunnelId: initialTunnel ? Number(initialTunnel.id) : null,
      inPort: null,
      remoteAddr: sourceHost ? formatVpsTargetAddress(sourceHost) : '',
      vpsHostId: sourceHost?.id ?? null,
      clearVpsHost: false,
      vpsHostName: sourceHost?.name,
      vpsHostOrigin: sourceHost?.origin,
      interfaceName: '',
      strategy: 'fifo',
      proxyProtocol: 0
    });
    setSelectedTunnel(initialTunnel);
    setErrors({});
    setModalOpen(true);
  };

  // 编辑转发
  const handleEdit = (forward: Forward) => {
    // API payloads may encode IDs as either numbers or strings. Normalize the
    // selected key so HeroUI can find the matching SelectItem reliably.
    const tunnelId = Number(forward.tunnelId);
    const vpsHostId = forward.vpsHostId === undefined || forward.vpsHostId === null
      ? null
      : Number(forward.vpsHostId);
    const selected = tunnels.find((tunnel) => String(tunnel.id) === String(forward.tunnelId));
    setIsEdit(true);
    setForm({
      id: forward.id,
      userId: forward.userId,
      name: forward.name,
      tunnelId: Number.isInteger(tunnelId) ? tunnelId : null,
      inPort: forward.inPort,
      remoteAddr: forward.remoteAddr.split(',').join('\n'),
      vpsHostId: Number.isInteger(vpsHostId) ? vpsHostId : null,
      clearVpsHost: false,
      vpsHostName: forward.vpsHostName,
      vpsHostOrigin: forward.vpsHostOrigin,
      interfaceName: forward.interfaceName || '',
      strategy: forward.strategy || 'fifo',
      proxyProtocol: parseProxyProtocol(forward.proxyProtocol)
    });
    setSelectedTunnel(selected || null);
    setErrors({});
    setModalOpen(true);
  };

  // Resolve shortcuts through the current account's server-provided choices.
  useEffect(() => {
    const search = new URLSearchParams(location.search);
    const tunnelId = search.get(CREATE_FORWARD_TUNNEL);
    const hostId = search.get('vpsHostId');
    const editId = search.get('editForwardId');
    if (tunnelId === null && hostId === null && editId === null) {
      handledLaunchRef.current = null;
      return;
    }
    if (loading || tunnelReadError || (editId !== null && forwardReadError) || handledLaunchRef.current === location.search) return;
    handledLaunchRef.current = location.search;

    if (editId !== null) {
      const forward = isAdministrator ? forwards.find(item => String(item.id) === editId) : undefined;
      if (forward && forward.status !== 2 && forward.status !== 3) handleEdit(forward);
      else toast.error('该转发规则当前不可编辑。');
    } else if (tunnelId !== null) {
      const tunnel = tunnels.find(item => String(item.id) === tunnelId);
      if (tunnel) handleAdd(undefined, tunnel);
      else toast.error('该隧道当前不可用于新建转发，请检查授权和状态。');
    } else {
      const host = vpsHosts.find(item => String(item.id) === hostId);
      if (!host?.canOperate) toast.error('该 VPS 不存在或你没有使用权限。');
      else if (tunnels.length > 0) handleAdd(host);
      else toast.error('请先获得可用的隧道授权。');
    }
    search.delete(CREATE_FORWARD_TUNNEL);
    search.delete('vpsHostId');
    search.delete('editForwardId');
    const remainingSearch = search.toString();
    navigate({ pathname: '/forward', search: remainingSearch ? `?${remainingSearch}` : '' }, { replace: true });
  }, [loading, location.search, navigate, tunnelReadError, tunnels, vpsHosts, forwardReadError, isAdministrator, forwards]);

  // 显示删除确认
  const handleDelete = (forward: Forward) => {
    setForwardToDelete(forward);
    setDeleteModalOpen(true);
  };

  // 确认删除转发
  const confirmDelete = async () => {
    if (!forwardToDelete) return;
    
    setDeleteLoading(true);
    try {
      const res = await deleteForward(forwardToDelete.id);
      if (res.code === 0) {
        toast.success(res.msg || '已进入删除同步队列');
        setDeleteModalOpen(false);
        loadData();
      } else {
        // 兼容旧入口：它现在同样走持久化节点清理，绝不会直接删库。
        const confirmed = window.confirm(`删除请求失败：${res.msg || '删除失败'}\n\n是否重新提交删除同步任务？`);
        if (confirmed) {
          const forceRes = await forceDeleteForward(forwardToDelete.id);
          if (forceRes.code === 0) {
            toast.success(forceRes.msg || '已进入删除同步队列');
            setDeleteModalOpen(false);
            loadData();
          } else {
            toast.error(forceRes.msg || '强制删除失败');
          }
        }
      }
    } catch (error) {
      console.error('删除失败:', error);
      toast.error('删除失败');
    } finally {
      setDeleteLoading(false);
    }
  };

  // 处理隧道选择变化
  const handleTunnelChange = (tunnelKey: string) => {
    const tunnelId = Number(tunnelKey);
    if (!Number.isInteger(tunnelId)) return;
    const tunnel = tunnels.find((item) => String(item.id) === tunnelKey);
    setSelectedTunnel(tunnel || null);
    setForm(prev => ({ ...prev, tunnelId }));
  };

  // 提交表单
  const handleSubmit = async () => {
    if (submitBusyRef.current) return;
    if (!validateForm()) return;
    submitBusyRef.current = true;
    setSubmitLoading(true);
    try {
      const processedRemoteAddr = form.remoteAddr
        .split('\n')
        .map(addr => addr.trim())
        .filter(addr => addr)
        .join(',');

      const addressCount = processedRemoteAddr.split(',').length;
      
      let res;
      if (isEdit) {
        // 更新时确保包含必要字段
        const updateData = {
          id: form.id,
          userId: form.userId,
          name: form.name,
          tunnelId: form.tunnelId,
          inPort: form.inPort,
          remoteAddr: processedRemoteAddr,
          vpsHostId: form.vpsHostId,
          clearVpsHost: form.clearVpsHost,
          interfaceName: form.interfaceName,
          strategy: addressCount > 1 ? form.strategy : 'fifo',
          proxyProtocol: form.proxyProtocol
        };
        res = await updateForward(updateData);
      } else {
        // 创建时不需要id和userId（后端会自动设置）
        const createData = {
          name: form.name,
          tunnelId: form.tunnelId,
          inPort: form.inPort,
          remoteAddr: processedRemoteAddr,
          vpsHostId: form.vpsHostId,
          interfaceName: form.interfaceName,
          strategy: addressCount > 1 ? form.strategy : 'fifo',
          proxyProtocol: form.proxyProtocol
        };
        res = await createForward({ ...createData, requestId: createRequests.current.get(createData) });
        if (res.code === 0) createRequests.current.acknowledge(createData);
      }
      
      if (res.code === 0) {
        toast.success(isEdit ? (res.msg === '操作成功' ? '修改成功' : res.msg) : (res.data?.forwardId ? res.msg : '创建成功'));
        setModalOpen(false);
        loadData();
      } else {
        toast.error(res.transportError && !isEdit
          ? '尚未确认创建结果，请先查看规则列表，勿重复添加'
          : res.msg || '操作失败');
        if (res.transportError) await loadData(false);
      }
    } catch (error) {
      console.error('提交失败:', error);
      toast.error(isEdit ? '操作失败' : '尚未确认创建结果，请先查看规则列表；重试会复用本次请求');
      if (!isEdit) await loadData(false);
    } finally {
      submitBusyRef.current = false;
      setSubmitLoading(false);
    }
  };

  // 处理服务开关
  const handleServiceToggle = async (forward: Forward) => {
    if (forward.status !== 1 && forward.status !== 0) {
      toast.error('转发正在同步或状态异常，暂不能操作');
      return;
    }
    if (operatingForwardIds.has(forward.id)) return;

    const targetState = !forward.serviceRunning;
    setOperatingForwardIds(prev => new Set(prev).add(forward.id));
    try {
      let res;
      if (targetState) {
        res = await resumeForwardService(forward.id);
      } else {
        res = await pauseForwardService(forward.id);
      }
      
      if (res.code === 0) {
        toast.success(res.msg || (targetState ? '恢复同步已开始' : '暂停同步已开始'));
        // A command timeout can still execute on a node. Always render the
        // persisted aggregate result instead of guessing locally.
        await loadData(false);
      } else {
        toast.error(res.msg || '操作失败');
      }
    } catch (error) {
      console.error('服务开关操作失败:', error);
      toast.error('网络错误，操作失败');
    } finally {
      setOperatingForwardIds(prev => {
        const next = new Set(prev);
        next.delete(forward.id);
        return next;
      });
    }
  };

  // 诊断转发
  const handleDiagnose = async (forward: Forward) => {
    setCurrentDiagnosisForward(forward);
    setDiagnosisModalOpen(true);
    setDiagnosisLoading(true);
    setDiagnosisResult(null);

    try {
      const response = await diagnoseForward(forward.id);
      if (response.code === 0) {
        setDiagnosisResult(response.data);
      } else {
        toast.error(response.msg || '诊断失败');
        setDiagnosisResult({
          forwardName: forward.name,
          timestamp: Date.now(),
          results: [{
            success: false,
            description: '诊断失败',
            nodeName: '-',
            nodeId: '-',
            targetIp: forward.remoteAddr.split(',')[0] || '-',
            message: response.msg || '诊断过程中发生错误'
          }]
        });
      }
    } catch (error) {
      console.error('诊断失败:', error);
      toast.error('网络错误，请重试');
      setDiagnosisResult({
        forwardName: forward.name,
        timestamp: Date.now(),
        results: [{
          success: false,
          description: '网络错误',
          nodeName: '-',
          nodeId: '-',
          targetIp: forward.remoteAddr.split(',')[0] || '-',
          message: '无法连接到服务器'
        }]
      });
    } finally {
      setDiagnosisLoading(false);
    }
  };

  // 一键 PING 以受限后台任务运行，避免浏览器 30 秒请求超时。
  const handleDiagnoseTunnelForwards = async (tunnelGroup: TunnelGroup) => {
    if (tunnelGroup.forwards.length === 0) {
      toast.error('该隧道暂无可检测的转发');
      return;
    }

    setTunnelPingModalOpen(true);
    await tunnelDiagnosis.start({
      tunnelId: tunnelGroup.tunnelId,
      tunnelName: tunnelGroup.tunnelName,
      totalForwards: tunnelGroup.forwards.length,
    });
  };

  const closeTunnelPingModal = () => {
    tunnelDiagnosis.close();
    setTunnelPingModalOpen(false);
  };

  // 获取连接质量
  const getQualityDisplay = (averageTime?: number, packetLoss?: number) => {
    if (averageTime === undefined || packetLoss === undefined) return null;
    
    if (averageTime < 30 && packetLoss === 0) return { text: '🚀 优秀', color: 'success' };
    if (averageTime < 50 && packetLoss === 0) return { text: '✨ 很好', color: 'success' };
    if (averageTime < 100 && packetLoss < 1) return { text: '👍 良好', color: 'primary' };
    if (averageTime < 150 && packetLoss < 2) return { text: '😐 一般', color: 'warning' };
    if (averageTime < 200 && packetLoss < 5) return { text: '😟 较差', color: 'warning' };
    return { text: '😵 很差', color: 'danger' };
  };

  // 格式化流量
  const formatFlow = (value: number): string => {
    if (value === 0) return '0 B';
    if (value < 1024) return value + ' B';
    if (value < 1024 * 1024) return (value / 1024).toFixed(2) + ' KiB';
    if (value < 1024 * 1024 * 1024) return (value / (1024 * 1024)).toFixed(2) + ' MiB';
    return (value / (1024 * 1024 * 1024)).toFixed(2) + ' GiB';
  };

  // 格式化入口地址
  const formatInAddress = (ipString: string, port: number): string => {
    if (!ipString || !port) return '';
    
    const ips = ipString.split(',').map(ip => ip.trim()).filter(ip => ip);
    if (ips.length === 0) return '';
    
    if (ips.length === 1) {
      const ip = ips[0];
      if (ip.includes(':') && !ip.startsWith('[')) {
        return `[${ip}]:${port}`;
      } else {
        return `${ip}:${port}`;
      }
    }
    
    const firstIp = ips[0];
    let formattedFirstIp;
    if (firstIp.includes(':') && !firstIp.startsWith('[')) {
      formattedFirstIp = `[${firstIp}]`;
    } else {
      formattedFirstIp = firstIp;
    }
    
    return `${formattedFirstIp}:${port} (+${ips.length - 1})`;
  };

  // 格式化远程地址
  const formatRemoteAddress = (addressString: string): string => {
    if (!addressString) return '';
    
    const addresses = addressString.split(',').map(addr => addr.trim()).filter(addr => addr);
    if (addresses.length === 0) return '';
    if (addresses.length === 1) return addresses[0];
    
    return `${addresses[0]} (+${addresses.length - 1})`;
  };

  // 检查是否有多个地址
  const hasMultipleAddresses = (addressString: string): boolean => {
    if (!addressString) return false;
    const addresses = addressString.split(',').map(addr => addr.trim()).filter(addr => addr);
    return addresses.length > 1;
  };

  // 显示地址列表弹窗
  const showAddressModal = (addressString: string, port: number | null, title: string) => {
    if (!addressString) return;
    
    let addresses: string[];
    if (port !== null) {
      // 入口地址处理
      const ips = addressString.split(',').map(ip => ip.trim()).filter(ip => ip);
      if (ips.length <= 1) {
        copyToClipboard(formatInAddress(addressString, port), title);
        return;
      }
      addresses = ips.map(ip => {
        if (ip.includes(':') && !ip.startsWith('[')) {
          return `[${ip}]:${port}`;
        } else {
          return `${ip}:${port}`;
        }
      });
    } else {
      // 远程地址处理
      addresses = addressString.split(',').map(addr => addr.trim()).filter(addr => addr);
      if (addresses.length <= 1) {
        copyToClipboard(addressString, title);
        return;
      }
    }
    
    setAddressList(addresses.map((address, index) => ({
      id: index,
      address,
      copying: false
    })));
    setAddressModalTitle(`${title} (${addresses.length}个)`);
    setAddressModalOpen(true);
  };

  // 复制到剪贴板
  const copyToClipboard = async (text: string, label: string = '内容') => {
    try {
      await navigator.clipboard.writeText(text);
      toast.success(`已复制${label}`);
    } catch (error) {
      toast.error('复制失败');
    }
  };

  // 复制地址
  const copyAddress = async (addressItem: AddressItem) => {
    try {
      setAddressList(prev => prev.map(item => 
        item.id === addressItem.id ? { ...item, copying: true } : item
      ));
      await copyToClipboard(addressItem.address, '地址');
    } catch (error) {
      toast.error('复制失败');
    } finally {
      setAddressList(prev => prev.map(item => 
        item.id === addressItem.id ? { ...item, copying: false } : item
      ));
    }
  };

  // 复制所有地址
  const copyAllAddresses = async () => {
    if (addressList.length === 0) return;
    const allAddresses = addressList.map(item => item.address).join('\n');
    await copyToClipboard(allAddresses, '所有地址');
  };

    // 导出转发数据
  const handleExport = () => {
    setSelectedTunnelForExport(null);
    setExportScope('tunnel');
    setExportData('');
    setExportedCount(0);
    setExportModalOpen(true);
  };

  // 执行导出
  const executeExport = () => {
    if (exportScope === 'tunnel' && !selectedTunnelForExport) {
      toast.error('请选择要导出的隧道');
      return;
    }

    setExportLoading(true);
    
    try {
      const forwardsToExport = selectForwardExportRecords(exportScope, selectedTunnelForExport, getSortedForwards(false), getSortedForwards());
      const exportBundle = createForwardExport(forwardsToExport, exportScope === 'tunnel' ? selectedTunnelForExport : null);
      setExportData(JSON.stringify(exportBundle, null, 2));
      setExportedCount(forwardsToExport.length);
    } catch (error) {
      console.error('导出失败:', error);
      setExportData('');
      setExportedCount(0);
      toast.error(error instanceof Error ? error.message : '导出失败');
    } finally {
      setExportLoading(false);
    }
  };

  // 复制导出数据
  const copyExportData = async () => {
    await copyToClipboard(exportData, '转发数据');
  };

  const downloadExportData = () => {
    if (!exportData) return;
    const url = URL.createObjectURL(new Blob([exportData], { type: 'application/json;charset=utf-8' }));
    const link = document.createElement('a');
    link.href = url;
    link.download = `forward-export-${new Date().toISOString().replace(/[:.]/g, '-')}.json`;
    document.body.appendChild(link);
    link.click();
    link.remove();
    window.setTimeout(() => URL.revokeObjectURL(url), 1000);
  };

  // 导入转发数据
  const handleImport = () => {
    setImportData('');
    setImportResults([]);
    setSelectedTunnelForImport(null);
    setImportModalOpen(true);
  };

  // 执行导入
  const executeImport = async () => {
    if (importBusyRef.current) return;
    if (!importData.trim()) {
      toast.error('请输入要导入的数据');
      return;
    }

    if (!selectedTunnelForImport) {
      toast.error('请选择要导入的隧道');
      return;
    }

    importBusyRef.current = true;
    setImportLoading(true);
    setImportResults([]); // 清空之前的结果

    try {
      const items = parseForwardImport(importData);

      if (items.length === 0) {
        throw new Error('没有可导入的转发记录');
      }

      const results: Array<{ line: string; success: boolean; message: string; forwardName?: string }> = [];
      const normalizeRemoteAddress = (value: string) => value.replace(/\s+/g, '').toLowerCase();
      const duplicateKeys = new Set(
        forwards
          .filter(forward => forward.tunnelId === selectedTunnelForImport)
          .map(forward => `${forward.name.trim().toLowerCase()}\u0000${normalizeRemoteAddress(forward.remoteAddr)}`)
      );
      const isValidTargetAddress = (value: string) => {
        const address = value.trim();
        let host = '';
        let rawPort = '';
        if (address.startsWith('[')) {
          const close = address.indexOf(']');
          if (close <= 1 || address.charAt(close + 1) !== ':') return false;
          host = address.slice(1, close);
          rawPort = address.slice(close + 2);
        } else {
          const separator = address.lastIndexOf(':');
          if (separator <= 0) return false;
          host = address.slice(0, separator);
          rawPort = address.slice(separator + 1);
        }
        const port = Number(rawPort);
        return Boolean(host.trim()) && /^\d+$/.test(rawPort) && Number.isInteger(port) && port >= 1 && port <= 65535;
      };

      for (const item of items) {
        const line = item.line;
        const name = typeof item.name === 'string' ? item.name.trim() : '';
        const remoteAddr = typeof item.remoteAddr === 'string' ? item.remoteAddr.trim() : '';
        if (!name || !remoteAddr) {
          results.push({ line, success: false, message: '目标地址和转发名称不能为空' });
          continue;
        }
        if (!remoteAddr.split(',').every(address => isValidTargetAddress(address))) {
          results.push({ line, success: false, message: '目标地址格式错误；支持域名/IPv4:端口及 [IPv6]:端口，多个地址用逗号分隔' });
          continue;
        }

        let portNumber: number | null = null;
        if (item.inPort !== null && item.inPort !== undefined && String(item.inPort).trim() !== '') {
          const port = Number(item.inPort);
          if (!Number.isInteger(port) || port < 1 || port > 65535) {
            results.push({ line, success: false, message: '入口端口格式错误，应为 1–65535 的整数' });
            continue;
          }
          portNumber = port;
        }

        const duplicateKey = `${name.toLowerCase()}\u0000${normalizeRemoteAddress(remoteAddr)}`;
        if (duplicateKeys.has(duplicateKey)) {
          results.push({ line, success: false, message: '已存在相同名称和目标地址的转发，已跳过' });
          continue;
        }
        const strategy = item.strategy === 'round' || item.strategy === 'rand' || item.strategy === 'fifo' || item.strategy === 'hash'
          ? item.strategy : 'fifo';
        let proxyProtocol: ProxyProtocolVersion;
        let interfaceName: string;
        try {
          proxyProtocol = parseProxyProtocol(item.proxyProtocol);
          interfaceName = parseForwardInterface(item.interfaceName);
        } catch (error) {
          results.push({ line, success: false, message: error instanceof Error ? error.message : '转发参数格式错误' });
          continue;
        }
        try {
          const payload = {
            name,
            tunnelId: selectedTunnelForImport,
            inPort: portNumber,
            remoteAddr,
            interfaceName,
            strategy,
            proxyProtocol
          };
          const response = await createForward({ ...payload, requestId: importRequests.current.get(payload) });
          if (response.code === 0) {
            duplicateKeys.add(duplicateKey);
            results.push({ line, success: true, message: response.data?.forwardId ? response.msg : '创建成功', forwardName: name });
          } else {
            results.push({ line, success: false, message: response.transportError
              ? '尚未确认创建结果；可重试导入，本次请求不会重复创建' : response.msg || '创建失败' });
          }
        } catch {
          results.push({ line, success: false, message: '网络异常，结果待确认；可重试导入，本次请求不会重复创建' });
        }
      }

      setImportResults(results);
      const successful = results.filter(result => result.success).length;
      const failed = results.length - successful;
      if (successful > 0) {
        toast.success(`导入完成：成功 ${successful} 条${failed ? `，失败或跳过 ${failed} 条` : ''}`);
        await loadData(false);
      } else {
        toast.error(`导入未创建任何转发（${failed} 条失败或跳过）`);
      }
    } catch (error) {
      console.error('导入失败:', error);
      const message = error instanceof Error ? error.message : '导入过程中发生错误';
      toast.error(message);
      setImportResults([{ line: '导入文件', success: false, message }]);
    } finally {
      importBusyRef.current = false;
      setImportLoading(false);
    }
  };

  // 获取策略显示
  const getStrategyDisplay = (strategy: string) => {
    switch (strategy) {
      case 'fifo':
        return { color: 'primary', text: '故障转移' };
      case 'round':
        return { color: 'success', text: '负载均衡' };
      case 'rand':
        return { color: 'warning', text: '随机' };
      case 'hash':
        return { color: 'secondary', text: 'IP 哈希' };
      default:
        return { color: 'default', text: '未知' };
    }
  };

  // 获取地址数量
  const getAddressCount = (addressString: string): number => {
    if (!addressString) return 0;
    const addresses = addressString.split('\n').map(addr => addr.trim()).filter(addr => addr);
    return addresses.length;
  };

  // 处理拖拽结束
  const handleDragEnd = async (event: DragEndEvent) => {
    const { active, over } = event;
    
    if (!active || !over || active.id === over.id) return;
    
    // 确保 forwardOrder 存在且有效
    if (!forwardOrder || forwardOrder.length === 0) return;
    
    const activeId = Number(active.id);
    const overId = Number(over.id);
    
    // 检查 ID 是否有效
    if (isNaN(activeId) || isNaN(overId)) return;
    
    const oldIndex = forwardOrder.indexOf(activeId);
    const newIndex = forwardOrder.indexOf(overId);
    
    if (oldIndex !== -1 && newIndex !== -1 && oldIndex !== newIndex) {
      const newOrder = arrayMove(forwardOrder, oldIndex, newIndex);
      setForwardOrder(newOrder);
      
      // 保存到localStorage
      try {
        localStorage.setItem('forward-order', JSON.stringify(newOrder));
      } catch (error) {
        console.warn('无法保存排序到localStorage:', error);
      }
      
      // 持久化到数据库
      try {
        const forwardsToUpdate = newOrder.map((id, index) => ({
          id,
          inx: index
        }));
        
        const response = await updateForwardOrder({ forwards: forwardsToUpdate });
        if (response.code === 0) {
          // 更新本地数据中的 inx 字段
          setForwards(prev => prev.map(forward => {
            const updatedForward = forwardsToUpdate.find(f => f.id === forward.id);
            if (updatedForward) {
              return { ...forward, inx: updatedForward.inx };
            }
            return forward;
          }));
        } else {
          toast.error('保存排序失败：' + (response.msg || '未知错误'));
        }
      } catch (error) {
        console.error('保存排序到数据库失败:', error);
        toast.error('保存排序失败，请重试');
      }
    }
  };

  // 传感器配置 - 使用默认配置避免错误
  const sensors = useSensors(
    useSensor(PointerSensor),
    useSensor(KeyboardSensor, {
      coordinateGetter: sortableKeyboardCoordinates,
    })
  );

  // 根据排序顺序获取转发列表
  const getSortedForwards = (applyFilters = true): Forward[] => {
    // 确保 forwards 数组存在且有效
    if (!forwards || forwards.length === 0) {
      return [];
    }
    
    const keyword = applyFilters ? forwardSearch.trim().toLowerCase() : '';
    const filteredForwards = (viewMode === 'direct' ? getDirectVisibleForwards(forwards) : forwards).filter(forward => {
      if (applyFilters && tunnelFilter !== 'all' && String(forward.tunnelId) !== tunnelFilter) return false;
      if (applyFilters && (statusFilter === 'pending' ? ![2, 3].includes(forward.status) : statusFilter !== 'all' && String(forward.status) !== statusFilter)) return false;
      return !keyword || [forward.name, forward.id, forward.tunnelName, getForwardEntryAddress(forward), forward.inPort, forward.remoteAddr, forward.userName, forward.vpsHostName].join(' ').toLowerCase().includes(keyword);
    });
    
    // 确保过滤后的转发列表有效
    if (!filteredForwards || filteredForwards.length === 0) {
      return [];
    }
    
    // 优先使用数据库中的 inx 字段进行排序
    const sortedForwards = [...filteredForwards].sort((a, b) => {
      const aInx = a.inx ?? 0;
      const bInx = b.inx ?? 0;
      return aInx - bInx;
    });
    
    // 如果数据库中没有排序信息，则使用本地存储的顺序
    if (forwardOrder && forwardOrder.length > 0 && sortedForwards.every(f => f.inx === undefined || f.inx === 0)) {
      const forwardMap = new Map(filteredForwards.map(f => [f.id, f]));
      const localSortedForwards: Forward[] = [];
      
      forwardOrder.forEach(id => {
        const forward = forwardMap.get(id);
        if (forward) {
          localSortedForwards.push(forward);
        }
      });
      
      // 添加不在排序列表中的转发（新添加的）
      filteredForwards.forEach(forward => {
        if (!forwardOrder.includes(forward.id)) {
          localSortedForwards.push(forward);
        }
      });
      
      return localSortedForwards;
    }
    
    return sortedForwards;
  };

  // 可拖拽的转发卡片组件
  const SortableForwardCard = ({ forward }: { forward: Forward }) => {
    // 确保 forward 对象有效
    if (!forward || !forward.id) {
      return null;
    }

    const {
      attributes,
      listeners,
      setNodeRef,
      transform,
      transition,
      isDragging,
    } = useSortable({ id: forward.id, disabled: Boolean(forwardSearch || tunnelFilter !== 'all' || statusFilter !== 'all') });

    const style = {
      transform: transform ? CSS.Transform.toString(transform) : undefined,
      transition: transition || undefined,
      opacity: isDragging ? 0.5 : 1,
    };

    return (
      <div ref={setNodeRef} style={style} {...attributes}>
        {renderForwardCard(forward, listeners)}
      </div>
    );
  };

  // 渲染转发卡片
  const renderForwardCard = (forward: Forward, listeners?: any) => {
    const statusDisplay = forwardStatusDisplay(
      forward.status, forward.syncError,
      forward.syncOperation === 'retarget' && forward.syncTotal != null
        ? { completed: forward.syncCompleted ?? 0, total: forward.syncTotal } : undefined,
    );
    const strategyDisplay = getStrategyDisplay(forward.strategy);
    const entryAddress = getForwardEntryAddress(forward);
    
    return (
      <Card key={forward.id} className="group shadow-sm border border-divider hover:shadow-md transition-shadow duration-200">
        <CardHeader className="pb-2">
          <div className="flex justify-between items-start w-full">
            <div className="flex-1 min-w-0">
                      {bulkSelectionMode && (
                <label className="flex items-center gap-2 mb-1 text-xs text-default-600">
                  <input
                    type="checkbox"
                    checked={bulkSelectedIds.has(forward.id)}
                    disabled={bulkApplying || bulkModalOpen || operatingForwardIds.has(forward.id)}
                    aria-label={`选择规则 ${forward.name}`}
                    onChange={event => {
                      const checked = event.target.checked;
                      setBulkSelectedIds(previous => {
                        const next = new Set(previous);
                        if (checked) next.add(forward.id); else next.delete(forward.id);
                        return next;
                      });
                    }}
                  />
                  选择
                </label>
              )}
              <h3 className="font-semibold text-foreground truncate text-sm">{forward.name}</h3>
              <p className="text-xs text-default-500 truncate">{forward.tunnelName}</p>
            </div>
            <div className="flex items-center gap-1.5 ml-2">
              {viewMode === 'direct' && (
                <div 
                  className={`cursor-grab active:cursor-grabbing p-2 text-default-400 hover:text-default-600 transition-colors touch-manipulation ${
                    isMobile 
                      ? 'opacity-100' // 移动端始终显示
                      : 'opacity-0 group-hover:opacity-100 sm:opacity-0 sm:group-hover:opacity-100'
                  }`}
                  {...listeners}
                  title={isMobile ? "长按拖拽排序" : "拖拽排序"}
                  style={{ touchAction: 'none' }}
                >
                  <svg className="w-4 h-4" fill="currentColor" viewBox="0 0 20 20">
                    <path d="M7 2a2 2 0 1 1 .001 4.001A2 2 0 0 1 7 2zm0 6a2 2 0 1 1 .001 4.001A2 2 0 0 1 7 8zm0 6a2 2 0 1 1 .001 4.001A2 2 0 0 1 7 14zm6-8a2 2 0 1 1-.001-4.001A2 2 0 0 1 13 6zm0 2a2 2 0 1 1 .001 4.001A2 2 0 0 1 13 8zm0 6a2 2 0 1 1 .001 4.001A2 2 0 0 1 13 14z" />
                  </svg>
                </div>
              )}
              <Switch
                size="sm"
                isSelected={forward.serviceRunning}
                onValueChange={() => handleServiceToggle(forward)}
                isDisabled={bulkApplying || (forward.status !== 1 && forward.status !== 0) || operatingForwardIds.has(forward.id)}
              />
              <Chip 
                color={statusDisplay.color as any} 
                variant="flat" 
                size="sm"
                className="text-xs"
              >
                {statusDisplay.text}
              </Chip>
            </div>
          </div>
        </CardHeader>
        
        <CardBody className="pt-0 pb-3">
          <div className="space-y-2">
            {forward.syncError && (
              <Alert color="warning" variant="flat" className="py-1 text-xs">
                {forward.syncError}
              </Alert>
            )}
            {/* 地址信息 */}
            <div className="space-y-1">
              <div 
                className={`cursor-pointer px-2 py-1 bg-default-50 dark:bg-default-100/50 rounded border border-default-200 dark:border-default-300 transition-colors duration-200 ${
                  hasMultipleAddresses(entryAddress) ? 'hover:bg-default-100 dark:hover:bg-default-200/50' : ''
                }`}
                onClick={() => showAddressModal(entryAddress, forward.inPort, '入口端口')}
                title={formatInAddress(entryAddress, forward.inPort)}
              >
                <div className="flex items-center justify-between">
                  <div className="flex items-center gap-1.5 min-w-0 flex-1">
                    <span className="text-xs font-medium text-default-600 flex-shrink-0">入口:</span>
                    <code className="text-xs font-mono text-foreground truncate min-w-0">
                      {formatInAddress(entryAddress, forward.inPort) || UNASSIGNED_ENTRY_ADDRESS}
                    </code>
                  </div>
                  {hasMultipleAddresses(entryAddress) && (
                    <svg className="w-3 h-3 text-default-400 flex-shrink-0" fill="none" stroke="currentColor" viewBox="0 0 24 24">
                      <path strokeLinecap="round" strokeLinejoin="round" strokeWidth={2} d="M8 16H6a2 2 0 01-2-2V6a2 2 0 012-2h8a2 2 0 012 2v2m-6 12h8a2 2 0 002-2v-8a2 2 0 00-2-2h-8a2 2 0 00-2 2v8a2 2 0 002 2z" />
                    </svg>
                  )}
                </div>
              </div>
              
              <div 
                className={`cursor-pointer px-2 py-1 bg-default-50 dark:bg-default-100/50 rounded border border-default-200 dark:border-default-300 transition-colors duration-200 ${
                  hasMultipleAddresses(forward.remoteAddr) ? 'hover:bg-default-100 dark:hover:bg-default-200/50' : ''
                }`}
                onClick={() => showAddressModal(forward.remoteAddr, null, '目标地址')}
                title={formatRemoteAddress(forward.remoteAddr)}
              >
                <div className="flex items-center justify-between">
                  <div className="flex items-center gap-1.5 min-w-0 flex-1">
                    <span className="text-xs font-medium text-default-600 flex-shrink-0">目标:</span>
                    <code className="text-xs font-mono text-foreground truncate min-w-0">
                      {formatRemoteAddress(forward.remoteAddr)}
                    </code>
                  </div>
                  {hasMultipleAddresses(forward.remoteAddr) && (
                    <svg className="w-3 h-3 text-default-400 flex-shrink-0" fill="none" stroke="currentColor" viewBox="0 0 24 24">
                      <path strokeLinecap="round" strokeLinejoin="round" strokeWidth={2} d="M8 16H6a2 2 0 01-2-2V6a2 2 0 012-2h8a2 2 0 012 2v2m-6 12h8a2 2 0 002-2v-8a2 2 0 00-2-2h-8a2 2 0 00-2 2v8a2 2 0 002 2z" />
                    </svg>
                  )}
                </div>
              </div>
            </div>

            <div className="flex flex-wrap gap-1.5 border-t border-divider pt-2">
              <Chip variant="flat" size="sm" className="max-w-full text-xs" color={isAdministrator ? 'secondary' : 'primary'}>
                {isAdministrator ? `创建 / 归属：${forward.userName || '未知用户'}` : `归属：${forward.userName || '我的账号'}`}
              </Chip>
              <Chip variant="flat" size="sm" className="max-w-full text-xs" color={forward.vpsHostId ? 'success' : 'default'}>
                {forward.vpsHostId
                  ? forward.vpsHostName && forward.vpsHostStatus !== 0
                    ? `关联 VPS：${forward.vpsHostName} · ${vpsOriginLabel(forward.vpsHostOrigin)}`
                    : `关联 VPS：${forward.vpsHostName || '已移除 VPS'}（历史记录）`
                  : '目标：手动填写'}
              </Chip>
              {(forward.proxyProtocol === 1 || forward.proxyProtocol === 2 || forward.proxyProtocol === 3) && (
                <Chip variant="flat" size="sm" className="max-w-full text-xs" color="warning" title="向目标传递真实客户端 IP，仅 TCP 生效">
                  {proxyProtocolLabel(forward.proxyProtocol)} · TCP
                </Chip>
              )}
            </div>

            {/* 统计信息 */}
            <div className="flex items-center justify-between pt-2 border-t border-divider">
              <Chip color={strategyDisplay.color as any} variant="flat" size="sm" className="text-xs">
                {strategyDisplay.text}
              </Chip>
              <div className="flex items-center gap-1">
                <Chip variant="flat" size="sm" className="text-xs" color="primary">
                  ↑{formatFlow(forward.inFlow || 0)}
                </Chip>
               
              </div>
              <Chip variant="flat" size="sm" className="text-xs" color="success">
                  ↓{formatFlow(forward.outFlow || 0)}
                </Chip>
            </div>
          </div>
          
          <div className="flex gap-1.5 mt-3">
            <Button
              size="sm"
              variant="flat"
              color="primary"
              onPress={() => handleEdit(forward)}
              isDisabled={bulkApplying || forward.status === 2 || forward.status === 3}
              className="flex-1 min-h-8"
              startContent={
                <svg className="w-3 h-3" fill="currentColor" viewBox="0 0 20 20">
                  <path d="M13.586 3.586a2 2 0 112.828 2.828l-.793.793-2.828-2.828.793-.793zM11.379 5.793L3 14.172V17h2.828l8.38-8.379-2.83-2.828z" />
                </svg>
              }
            >
              编辑
            </Button>
            <Button
              size="sm"
              variant="flat"
              color="warning"
              onPress={() => handleDiagnose(forward)}
              isDisabled={bulkApplying || forward.status === 3}
              className="flex-1 min-h-8"
              startContent={
                <svg className="w-3 h-3" fill="currentColor" viewBox="0 0 20 20">
                  <path fillRule="evenodd" d="M8.257 3.099c.765-1.36 2.722-1.36 3.486 0l5.58 9.92c.75 1.334-.213 2.98-1.742 2.98H4.42c-1.53 0-2.493-1.646-1.743-2.98l5.58-9.92zM11 13a1 1 0 11-2 0 1 1 0 012 0zm-1-8a1 1 0 00-1 1v3a1 1 0 002 0V6a1 1 0 00-1-1z" clipRule="evenodd" />
                </svg>
              }
            >
              PING
            </Button>
            <Button
              size="sm"
              variant="flat"
              color="danger"
              onPress={() => handleDelete(forward)}
              isDisabled={bulkApplying || forward.status === 3}
              className="flex-1 min-h-8"
              startContent={
                <svg className="w-3 h-3" fill="currentColor" viewBox="0 0 20 20">
                  <path fillRule="evenodd" d="M9 2a1 1 0 000 2h2a1 1 0 100-2H9z" clipRule="evenodd" />
                  <path fillRule="evenodd" d="M10 18a8 8 0 100-16 8 8 0 000 16zM8 7a1 1 0 012 0v4a1 1 0 11-2 0V7zM12 7a1 1 0 012 0v4a1 1 0 11-2 0V7z" clipRule="evenodd" />
                </svg>
              }
            >
              删除
            </Button>
          </div>
        </CardBody>
      </Card>
    );
  };

  if (loading) {
    return (
      
        <div className="flex items-center justify-center h-64">
          <div className="flex items-center gap-3">
            <Spinner size="sm" />
            <span className="text-default-600">正在加载...</span>
          </div>
        </div>

      
    );
  }

  const userGroups = groupForwardsByUserAndTunnel();
  const visibleForwards = getSortedForwards();
  const exportCandidateCount = exportModalOpen
    ? selectForwardExportRecords(exportScope, selectedTunnelForExport, getSortedForwards(false), visibleForwards).length : 0;
  const tablePageCount = Math.max(1, Math.ceil(visibleForwards.length / tablePageSize));
  const currentTablePage = Math.min(tablePage, tablePageCount);
  const pagedForwards = visibleForwards.slice((currentTablePage - 1) * tablePageSize, currentTablePage * tablePageSize);
  const canAddForward = !tunnelReadError && tunnels.length > 0;
  const emptyRules = (
    <div className="console-filter-empty">
      {forwardReadError ? <>
        <strong>转发列表暂时无法读取</strong><p>请重试加载规则。</p>
        <Button size="sm" variant="flat" onPress={() => void loadData()}>重新加载</Button>
      </> : tunnelReadError ? <>
        <strong>隧道列表暂时无法读取</strong><p>请重试加载，再选择要使用的隧道。</p>
        <Button size="sm" variant="flat" onPress={() => void loadData()}>重新加载</Button>
      </> : canAddForward ? <>
        <strong>还没有转发规则</strong><p>选择隧道并填写目标地址，创建第一条转发。</p>
        <Button size="sm" color="primary" onPress={() => handleAdd()}>创建第一条转发</Button>
      </> : <>
        <strong>暂无可用隧道</strong>
        <p>{isAdministrator ? '先配置并启用一条隧道。' : '请先获取有效的隧道授权。'}</p>
        <Button size="sm" variant="flat" onPress={() => navigate('/tunnel')}>查看隧道</Button>
      </>}
    </div>
  );

  return (
    
      <div className="console-forward-page px-3 lg:px-6 py-8">
        {/* 页面头部 */}
        <div className="console-page-heading">
          <div className="flex-1">
            <h1 className="text-xl font-bold text-foreground sm:text-2xl">转发管理</h1>
            <p className="mt-1 text-sm text-default-500">
              {isAdministrator
                ? '管理全部转发规则，查看入口、目标与运行状态。'
                : '使用已授权的隧道，管理自己的转发规则。'}
            </p>
          </div>
          <div className="flex flex-wrap items-center justify-end gap-3">
            <Button
              size="sm" variant="flat" color={bulkSelectionMode ? 'secondary' : 'default'}
              isDisabled={bulkApplying || bulkModalOpen}
              onPress={() => {
                setBulkSelectionMode(previous => !previous);
                setBulkSelectedIds(new Set());
              }}
            >{bulkSelectionMode ? '退出选择' : '批量修改'}</Button>
            {isAdministrator && viewMode === 'direct' && (
              <Button
                size="sm"
                variant="flat"
                color={adminOnlyMyForwards ? 'primary' : 'default'}
                onPress={() => {
                  const next = !adminOnlyMyForwards;
                  setAdminOnlyMyForwards(next);
                  try {
                    localStorage.setItem('forward-admin-only-mine', String(next));
                  } catch {
                    // The filter remains usable even if storage is blocked.
                  }
                }}
              >
                {adminOnlyMyForwards ? '仅看我的' : '全部用户'}
              </Button>
            )}
            <div className="console-segment" aria-label="转发显示方式">
              {(['table', 'cards', 'grouped'] as const).map(mode => <button key={mode} type="button" aria-pressed={mode === 'grouped' ? viewMode === 'grouped' : viewMode === 'direct' && listPresentation === mode} onClick={() => {
                if ((mode === 'grouped') !== (viewMode === 'grouped')) handleViewModeChange();
                if (mode !== 'grouped') { setListPresentation(mode); try { localStorage.setItem('forward-presentation', mode); } catch { /* Session-only preference. */ } }
              }}><ConsoleIcon name={mode === 'table' ? 'list' : mode === 'cards' ? 'grid' : 'user'} size={13}/>{mode === 'table' ? '列表' : mode === 'cards' ? '卡片' : '分组'}</button>)}
            </div>
            {/* 导入按钮 */}
            <Button
              size="sm"
              variant="flat"
              color="default"
              onPress={handleImport}
              isDisabled={!canAddForward}
            >
              导入
            </Button>
            
            {/* 导出按钮 */}
            <Button
              size="sm"
              variant="flat"
              color="default"
              onPress={handleExport}
              isLoading={exportLoading}
          
            >
              导出
            </Button>

            <Button
              size="sm"
              variant="solid"
              color="primary"
              startContent={<ConsoleIcon name="plus" size={15}/>}
              onPress={() => handleAdd()}
              isDisabled={!canAddForward}
             
            >
              新增转发
            </Button>
            
        
          </div>
        </div>

        {(forwardReadError || tunnelReadError || hasPending) && forwards.length > 0 && (
          <p className="mb-4 text-sm text-warning-700" role="status">
            {forwardReadError ? '转发列表暂未更新。' : tunnelReadError
              ? '暂时无法读取可用隧道。' : `${pendingCount} 条规则等待节点确认，无需重复提交。`}{' '}
            <button type="button" className="underline" onClick={() => void loadData(false)}>刷新状态</button>
          </p>
        )}

<ConsoleStats items={[
          { label: '全部规则', value: forwards.length, detail: '当前账户可管理的转发' },
          { label: '正常运行', value: forwards.filter(item => item.status === 1 && item.syncOperation !== 'retarget').length, detail: '已完成同步', tone: 'success' },
          { label: '已暂停', value: forwards.filter(item => item.status === 0).length, detail: '保留规则配置' },
          { label: '需要关注', value: forwards.filter(item => item.syncOperation === 'retarget' || ![0, 1].includes(item.status)).length, detail: '异常或正在同步', tone: 'warning' },
        ]}/>
        <div className="console-toolbar">
          <ConsoleSearch value={forwardSearch} onChange={setForwardSearch} placeholder="搜索规则、入口、目标或用户…"/>
          <select className="console-filter-select" aria-label="按隧道筛选" value={tunnelFilter} onChange={event => setTunnelFilter(event.target.value)}><option value="all">全部隧道</option>{tunnels.map(tunnel => <option value={tunnel.id} key={tunnel.id}>{tunnel.name}</option>)}</select>
          <select className="console-filter-select" aria-label="按状态筛选" value={statusFilter} onChange={event => setStatusFilter(event.target.value)}><option value="all">全部状态</option><option value="1">正常</option><option value="0">暂停</option><option value="-1">异常</option><option value="pending">同步中</option></select>
          <div className="console-toolbar-tail"><span>{visibleForwards.length} 条结果</span>{(forwardSearch || tunnelFilter !== 'all' || statusFilter !== 'all') && <button type="button" onClick={clearFilters}>清空筛选</button>}</div>
        </div>


        {bulkSelectionMode && (
          <div className="flex flex-wrap items-center gap-3 mb-5 p-3 border border-divider rounded-lg bg-default-50">
            <span className="text-sm">已选择 {bulkSelectedIds.size} 条规则</span>
            <Button size="sm" variant="light" isDisabled={bulkModalOpen} onPress={() => setBulkSelectedIds(new Set(getSortedForwards().map(forward => forward.id)))}>选择全部筛选结果</Button>
            <Button size="sm" variant="light" isDisabled={bulkModalOpen} onPress={() => setBulkSelectedIds(new Set())}>清空选择</Button>
            <Button size="sm" color="secondary" isDisabled={bulkSelectedIds.size === 0 || bulkModalOpen || operatingForwardIds.size > 0} onPress={() => {
              invalidateBulkPreview();
              setBulkFields({ remoteAddr: false, interfaceName: false, strategy: false, proxyProtocol: false });
              setBulkValues({ remoteAddr: '', interfaceName: '', strategy: 'fifo', proxyProtocol: '0' });
              setBulkModalOpen(true);
            }}>设置修改字段</Button>
            <span className="text-xs text-default-500">仅更新勾选字段；暂停、异常或同步中的规则会跳过。</span>
          </div>
        )}

        {/* 根据显示模式渲染不同内容 */}
        {forwards.length === 0 ? emptyRules : visibleForwards.length === 0 ? <ConsoleEmpty onClear={clearFilters}/> : viewMode === 'direct' && listPresentation === 'table' ? (
          <div className="console-table-panel">
            {!isAdministrator && userGroups.flatMap(group => group.tunnelGroups).length > 0 && <div className="flex flex-wrap gap-2 p-3 border-b border-divider">{userGroups.flatMap(group => group.tunnelGroups).map(group => <Button key={group.tunnelId} size="sm" variant="flat" onPress={() => handleDiagnoseTunnelForwards(group)}>{group.tunnelName} · 一键 PING</Button>)}</div>}
            <div className="console-table-scroll" tabIndex={0} role="region" aria-label="转发规则列表，可横向滚动">
              <table className="console-table"><thead><tr>
                {bulkSelectionMode && <th>选择</th>}<th>规则名称</th><th>入口地址</th><th>目标地址</th><th>状态</th><th>计费流量</th><th>出站模式</th><th>操作</th>
              </tr></thead><tbody>{pagedForwards.map(forward => {
                const status = forwardStatusDisplay(
                  forward.status, forward.syncError,
                  forward.syncOperation === 'retarget' && forward.syncTotal != null
                    ? { completed: forward.syncCompleted ?? 0, total: forward.syncTotal } : undefined,
                );
                const entry = getForwardEntryAddress(forward);
                return <tr key={forward.id}>
                  {bulkSelectionMode && <td><input type="checkbox" aria-label={`选择规则 ${forward.name}`} checked={bulkSelectedIds.has(forward.id)} disabled={bulkApplying || bulkModalOpen || operatingForwardIds.has(forward.id)} onChange={event => { const checked = event.target.checked; setBulkSelectedIds(previous => { const next = new Set(previous); if (checked) next.add(forward.id); else next.delete(forward.id); return next; }); }}/></td>}
                  <td className="console-cell-name"><span className="console-table-name" title={forward.name}>{forward.name}</span><span className="console-table-secondary">#{forward.id} · {forward.userName || '我的账号'}{forward.vpsHostName ? ` · ${forward.vpsHostName}` : ''}</span></td>
                  <td data-label="入口地址"><button type="button" className="console-address-button" disabled={!entry} title={formatInAddress(entry, forward.inPort)} onClick={() => showAddressModal(entry, forward.inPort, '入口端口')}>{formatInAddress(entry, forward.inPort) || UNASSIGNED_ENTRY_ADDRESS}</button><span className="console-table-secondary">{forward.tunnelName}</span></td>
                  <td data-label="目标地址"><button type="button" className="console-address-button" title={forward.remoteAddr} onClick={() => showAddressModal(forward.remoteAddr, null, '目标地址')}>{formatRemoteAddress(forward.remoteAddr)}</button>{(forward.proxyProtocol === 1 || forward.proxyProtocol === 2 || forward.proxyProtocol === 3) && <span className="console-table-secondary">{proxyProtocolLabel(forward.proxyProtocol)} · TCP</span>}</td>
                  <td data-label="状态"><div className="flex items-center gap-2"><span className={`console-status-dot status-${status.color}`}/><span>{status.text}</span></div>{forward.syncError && <span className="console-table-secondary text-warning" title={forward.syncError}>{forward.syncError}</span>}</td>
                  <td data-label="计费流量" className="whitespace-nowrap"><span title="客户端计费上传">↑ {formatFlow(forward.inFlow || 0)}</span><span className="console-table-secondary" title="客户端计费下载">↓ {formatFlow(forward.outFlow || 0)}</span></td>
                  <td data-label="出站模式">{getStrategyDisplay(forward.strategy).text}{forward.interfaceName && <span className="console-table-secondary" title={forward.interfaceName}>{forward.interfaceName}</span>}</td>
                  <td className="console-cell-actions"><div className="flex items-center gap-2">
                    <Switch size="sm" aria-label={`${forward.serviceRunning ? '暂停' : '启动'}规则 ${forward.name}`} isSelected={forward.serviceRunning} onValueChange={() => handleServiceToggle(forward)} isDisabled={bulkApplying || (forward.status !== 1 && forward.status !== 0) || operatingForwardIds.has(forward.id)}/>
                    <Button size="sm" variant="light" isIconOnly aria-label={`编辑规则 ${forward.name}`} onPress={() => handleEdit(forward)} isDisabled={bulkApplying || forward.status === 2 || forward.status === 3}><ConsoleIcon name="edit" size={15}/></Button>
                    <Dropdown><DropdownTrigger><Button size="sm" variant="light" isIconOnly aria-label={`更多操作 ${forward.name}`}><ConsoleIcon name="more" size={17}/></Button></DropdownTrigger><DropdownMenu aria-label={`${forward.name} 操作`}>
                      <DropdownItem key="diagnose" onPress={() => handleDiagnose(forward)} isDisabled={bulkApplying || forward.status === 3}>PING 诊断</DropdownItem>
                      <DropdownItem key="address" onPress={() => showAddressModal(entry, forward.inPort, '入口端口')}>查看与复制入口</DropdownItem>
                      <DropdownItem key="delete" className="text-danger" color="danger" onPress={() => handleDelete(forward)} isDisabled={bulkApplying || forward.status === 3}>删除规则</DropdownItem>
                    </DropdownMenu></Dropdown>
                  </div></td>
                </tr>;
              })}</tbody></table>
            </div>
            <div className="console-table-footer"><span>共 {visibleForwards.length} 条 · 第 {currentTablePage} / {tablePageCount} 页</span><div className="flex items-center gap-2"><select className="console-filter-select" aria-label="每页规则数量" value={tablePageSize} onChange={event => setTablePageSize(Number(event.target.value))}>{[20, 50, 100].map(size => <option value={size} key={size}>{size} 条 / 页</option>)}</select><button type="button" disabled={currentTablePage <= 1} onClick={() => setTablePage(currentTablePage - 1)}>上一页</button><button type="button" disabled={currentTablePage >= tablePageCount} onClick={() => setTablePage(currentTablePage + 1)}>下一页</button></div></div>
          </div>
        ) : viewMode === 'grouped' ? (
          /* 按用户和隧道分组的转发列表 */
          userGroups.length > 0 ? (
            <div className="space-y-6">
              {userGroups.map((userGroup) => (
                <Card key={userGroup.userId || 'unknown'} className="shadow-sm border border-divider w-full overflow-hidden">
                  <CardHeader className="pb-3">
                    <div className="flex items-center justify-between w-full min-w-0">
                      <div className="flex items-center gap-3 min-w-0 flex-1">
                        <div className="w-10 h-10 bg-primary-100 dark:bg-primary-900/30 rounded-full flex items-center justify-center flex-shrink-0">
                          <svg className="w-5 h-5 text-primary" fill="currentColor" viewBox="0 0 20 20">
                            <path fillRule="evenodd" d="M10 9a3 3 0 100-6 3 3 0 000 6zm-7 9a7 7 0 1114 0H3z" clipRule="evenodd" />
                          </svg>
                        </div>
                        <div className="min-w-0 flex-1">
                          <h2 className="text-base font-medium text-foreground truncate max-w-[150px] sm:max-w-[250px] md:max-w-[350px] lg:max-w-[450px]">{userGroup.userName}</h2>
                          <p className="text-xs text-default-500 truncate max-w-[150px] sm:max-w-[250px] md:max-w-[350px] lg:max-w-[450px]">
                            {userGroup.tunnelGroups.length} 个隧道，
                            {userGroup.tunnelGroups.reduce((total, tg) => total + tg.forwards.length, 0)} 个转发
                          </p>
                        </div>
                      </div>
                      <Chip color="primary" variant="flat" size="sm" className="text-xs flex-shrink-0 ml-2">
                        创建 / 归属用户
                      </Chip>
                    </div>
                  </CardHeader>
                  
                  <CardBody className="pt-0">
                    <Accordion variant="splitted" className="px-0">
                      {userGroup.tunnelGroups.map((tunnelGroup) => (
                        <AccordionItem
                          key={tunnelGroup.tunnelId}
                          aria-label={tunnelGroup.tunnelName}
                          title={
                            <div className="flex items-center justify-between w-full min-w-0 pr-4">
                              <div className="flex items-center gap-3 min-w-0 flex-1">
                                <div className="w-8 h-8 bg-success-100 dark:bg-success-900/30 rounded-lg flex items-center justify-center flex-shrink-0">
                                  <svg className="w-4 h-4 text-success" fill="none" stroke="currentColor" viewBox="0 0 24 24">
                                    <path strokeLinecap="round" strokeLinejoin="round" strokeWidth={2} d="M13 10V3L4 14h7v7l9-11h-7z" />
                                  </svg>
                                </div>
                                <div className="min-w-0 flex-1">
                                  <h3 className="text-sm font-medium text-foreground truncate max-w-[120px] sm:max-w-[200px] md:max-w-[300px] lg:max-w-[400px]">{tunnelGroup.tunnelName}</h3>
                                </div>
                              </div>
                              <div className="flex items-center gap-2 flex-shrink-0 ml-2">
                                <Chip variant="flat" size="sm" className="text-xs">
                                  {tunnelGroup.forwards.filter(f => f.serviceRunning).length}/{tunnelGroup.forwards.length}
                                </Chip>
                              </div>
                            </div>
                          }
                          className="shadow-none border border-divider"
                        >
                          <div className="flex flex-col gap-2 border-b border-divider px-4 pb-3 pt-1 sm:flex-row sm:items-center sm:justify-between">
                            <p className="text-xs text-default-500">检测全部转发的分段 TCP 连通性；每 20 条自动分批，30 秒冷却</p>
                            <Button
                              size="sm"
                              color="primary"
                              variant="flat"
                              className="min-h-9 flex-shrink-0"
                              onPress={() => handleDiagnoseTunnelForwards(tunnelGroup)}
                            >
                              一键 PING
                            </Button>
                          </div>
                          <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4 2xl:grid-cols-5 gap-4 p-4">
                            {tunnelGroup.forwards.map((forward) => renderForwardCard(forward, undefined))}
                          </div>
                        </AccordionItem>
                      ))}
                    </Accordion>
                  </CardBody>
                </Card>
              ))}
            </div>
          ) : (
            emptyRules
          )
        ) : (
          /* 直接显示模式 */
          forwards.length > 0 ? (
            <>
              {!isAdministrator && userGroups.flatMap((group) => group.tunnelGroups).length > 0 && (
                <Card className="mb-4 border border-primary-200 bg-primary-50/50 shadow-none dark:border-primary-300/20 dark:bg-primary-100/10">
                  <CardBody className="gap-3 p-3 sm:flex-row sm:items-center sm:justify-between">
                    <p className="text-sm text-default-700 dark:text-default-300">按隧道检测全部转发链路</p>
                    <div className="flex flex-wrap gap-2">
                      {userGroups.flatMap((group) => group.tunnelGroups).map((tunnelGroup) => (
                        <Button
                          key={tunnelGroup.tunnelId}
                          size="sm"
                          color="primary"
                          variant="flat"
                          onPress={() => handleDiagnoseTunnelForwards(tunnelGroup)}
                        >
                          {tunnelGroup.tunnelName} · 一键 PING
                        </Button>
                      ))}
                    </div>
                  </CardBody>
                </Card>
              )}
              <DndContext
                sensors={sensors}
                collisionDetection={closestCenter}
                onDragEnd={handleDragEnd}
                onDragStart={() => {}} // 添加空的 onDragStart 处理器
              >
                <SortableContext
                  items={getSortedForwards().map(f => f.id || 0).filter(id => id > 0)}
                  strategy={rectSortingStrategy}
                >
                  <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4 2xl:grid-cols-5 gap-4">
                    {getSortedForwards().map((forward) => (
                      forward && forward.id ? (
                        <SortableForwardCard key={forward.id} forward={forward} />
                      ) : null
                    ))}
                  </div>
                </SortableContext>
              </DndContext>
            </>
          ) : (
            emptyRules
          )
        )}

        <Modal isOpen={bulkModalOpen} onOpenChange={open => {
          if (!bulkApplying && !bulkPreviewLoading) setBulkModalOpen(open);
        }} isDismissable={!bulkApplying && !bulkPreviewLoading} isKeyboardDismissDisabled={bulkApplying || bulkPreviewLoading} hideCloseButton={bulkApplying || bulkPreviewLoading} size="5xl" scrollBehavior="inside" placement="center">
          <ModalContent>
            <ModalHeader className="flex flex-col gap-1">
              <span>选择性批量修改 · {bulkSelectedIds.size} 条规则</span>
              <span className="text-sm font-normal text-default-500">勾选要修改的字段，预览后应用；未勾选字段、隧道、端口、归属及 VPS 关联保持原值。</span>
            </ModalHeader>
            <ModalBody>
              <Alert color="warning" variant="flat">
                当前更新接口会重建所选规则的节点服务，可能中断这些规则的现有连接。检查时已暂停、异常或同步中的规则会跳过；分条执行且没有整体回滚。执行期间请避免在其他页面同时编辑或暂停这些规则。
              </Alert>
              <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
                <div className="md:col-span-2 space-y-2">
                  <Switch size="sm" isSelected={bulkFields.remoteAddr} isDisabled={bulkApplying || bulkPreviewLoading} onValueChange={enabled => setBulkField('remoteAddr', enabled)}>修改目标地址</Switch>
                  <Textarea aria-label="批量目标地址" placeholder="每行一个 IP / 域名:端口，IPv6 使用 [地址]:端口" value={bulkValues.remoteAddr} isDisabled={!bulkFields.remoteAddr || bulkApplying || bulkPreviewLoading} onValueChange={value => setBulkValue('remoteAddr', value)} variant="bordered" minRows={2} />
                </div>
                <div className="space-y-2">
                  <Switch size="sm" isSelected={bulkFields.interfaceName} isDisabled={bulkApplying || bulkPreviewLoading} onValueChange={enabled => setBulkField('interfaceName', enabled)}>修改出口接口 / IP</Switch>
                  <Input aria-label="批量出口接口或 IP" placeholder="勾选后留空可清除此字段" value={bulkValues.interfaceName} isDisabled={!bulkFields.interfaceName || bulkApplying || bulkPreviewLoading} onValueChange={value => setBulkValue('interfaceName', value)} variant="bordered" />
                </div>
                <div className="space-y-2">
                  <Switch size="sm" isSelected={bulkFields.strategy} isDisabled={bulkApplying || bulkPreviewLoading} onValueChange={enabled => setBulkField('strategy', enabled)}>修改出站模式</Switch>
                  <Select aria-label="批量出站模式" selectedKeys={[bulkValues.strategy]} isDisabled={!bulkFields.strategy || bulkApplying || bulkPreviewLoading} onSelectionChange={keys => {
                    const key = Array.from(keys)[0];
                    if (key) setBulkValue('strategy', String(key));
                  }} variant="bordered">
                    <SelectItem key="fifo">故障转移</SelectItem>
                    <SelectItem key="round">负载均衡</SelectItem>
                    <SelectItem key="rand">随机模式</SelectItem>
                    <SelectItem key="hash">IP 哈希模式</SelectItem>
                  </Select>
                </div>
                <div className="md:col-span-2 space-y-2">
                  <Switch size="sm" isSelected={bulkFields.proxyProtocol} isDisabled={bulkApplying || bulkPreviewLoading} onValueChange={enabled => setBulkField('proxyProtocol', enabled)}>修改发送 Proxy Protocol</Switch>
                  <Select aria-label="批量发送 Proxy Protocol" selectedKeys={[bulkValues.proxyProtocol]} isDisabled={!bulkFields.proxyProtocol || bulkApplying || bulkPreviewLoading} disallowEmptySelection onSelectionChange={keys => {
                    const key = Array.from(keys)[0];
                    if (key !== undefined) setBulkValue('proxyProtocol', String(key));
                  }} variant="bordered" description={PROXY_PROTOCOL_DESCRIPTION}>
                    <SelectItem key="0">关闭</SelectItem>
                    <SelectItem key="1">PROXY v1</SelectItem>
                    <SelectItem key="2">PROXY v2</SelectItem>
                    <SelectItem key="3">PROXY v2 · 来源兼容</SelectItem>
                  </Select>
                </div>
              </div>
              {bulkPlan.length > 0 && (
                <div className="space-y-3 mt-2" aria-live="polite">
                  <p className="text-sm">预览：{bulkPlan.filter(entry => entry.state === 'ready').length} 条可应用，{bulkPlan.filter(entry => entry.state === 'skipped').length} 条跳过。应用前会再次检查最新配置；冲突规则需重新预览。</p>
                  {bulkPlan.map(entry => {
                    const result = bulkResults[entry.id];
                    const state = result?.state || entry.state;
                    const color = state === 'success' ? 'success' : state === 'failed' || state === 'conflict' ? 'danger' : state === 'applying' ? 'primary' : 'default';
                    const label = { ready: '待应用', skipped: '跳过', applying: '执行中', success: '成功', failed: '失败', conflict: '冲突' }[state];
                    const displayValue = (field: BulkForwardField, value: string) => field === 'proxyProtocol' ? proxyProtocolLabel(value) : field === 'strategy' ? (({ fifo: '主备', round: '轮询', rand: '随机', hash: 'IP 哈希' } as Record<string, string>)[value] || value) : value || '（空）';
                    return (
                      <div key={entry.id} className="rounded-lg border border-divider p-3 space-y-2">
                        <div className="flex flex-wrap items-center justify-between gap-2">
                          <span className="text-sm font-medium break-all">{entry.name} <span className="text-default-400">#{entry.id}</span></span>
                          <div className="flex items-center gap-2">
                            <Chip size="sm" variant="flat" color={color}>{label}</Chip>
                            {state === 'failed' && <Button size="sm" color="warning" variant="flat" isDisabled={bulkApplying || bulkPreviewLoading} onPress={() => void applyBulkChanges(entry.id)}>重试此条</Button>}
                          </div>
                        </div>
                        {entry.changes.map(change => (
                          <div key={change.field} className="grid grid-cols-1 sm:grid-cols-[7rem_1fr_1fr] gap-2 text-xs">
                            <span className="text-default-500">{bulkForwardFieldLabels[change.field]}</span>
                            <div className="break-all whitespace-pre-wrap"><span className="text-default-500">原值：</span>{displayValue(change.field, change.before)}</div>
                            <div className="break-all whitespace-pre-wrap text-primary"><span className="text-default-500">新值：</span>{displayValue(change.field, change.after)}</div>
                          </div>
                        ))}
                        <p className={`text-xs break-all ${state === 'failed' || state === 'conflict' ? 'text-danger' : 'text-default-500'}`}>{result?.message || entry.message}</p>
                      </div>
                    );
                  })}
                </div>
              )}
            </ModalBody>
            <ModalFooter>
              <Button variant="light" isDisabled={bulkApplying || bulkPreviewLoading} onPress={() => setBulkModalOpen(false)}>关闭</Button>
              <Button variant="flat" color="secondary" isLoading={bulkPreviewLoading} isDisabled={bulkApplying || !Object.values(bulkFields).some(Boolean)} onPress={() => void previewBulkChanges()}>预览修改</Button>
              <Button color="primary" isLoading={bulkApplying} isDisabled={bulkPreviewLoading || !bulkPlan.some(entry => entry.state === 'ready' && !bulkResults[entry.id])} onPress={() => void applyBulkChanges()}>应用预览中的修改</Button>
            </ModalFooter>
          </ModalContent>
        </Modal>

        {/* 新增/编辑模态框 */}
        <Modal 
          isOpen={modalOpen}
          onOpenChange={open => { if (!submitBusyRef.current) setModalOpen(open); }}
          isDismissable={!submitLoading}
          isKeyboardDismissDisabled={submitLoading}
          size="2xl"
          scrollBehavior="outside"
          backdrop="blur"
          placement="center"
        >
          <ModalContent>
            {(onClose) => (
              <>
                <ModalHeader className="flex flex-col gap-1">
                  <h2 className="text-xl font-bold">
                    {isEdit ? '编辑转发' : '新增转发'}
                  </h2>
                  <p className="text-small text-default-500">
                    {isEdit ? '修改现有转发配置的信息' : '创建新的转发配置'}
                  </p>
                </ModalHeader>
                <ModalBody>
                  <div className="space-y-4 pb-4">
                    <Input
                      label="转发名称"
                      placeholder="请输入转发名称"
                      value={form.name}
                      onChange={(e) => setForm(prev => ({ ...prev, name: e.target.value }))}
                      isInvalid={!!errors.name}
                      errorMessage={errors.name}
                      variant="bordered"
                    />
                    
                    {!customer && <Select
                      label="关联托管 VPS（可选）"
                      placeholder="选择目标服务所在的 VPS"
                      selectedKeys={form.vpsHostId !== null ? [String(form.vpsHostId)] : ['0']}
                      onSelectionChange={(keys) => {
                        if (keys === 'all') return;
                        const selectedKey = Array.from(keys)[0];
                        if (selectedKey === undefined) return;
                        if (String(selectedKey) === '0') {
                          setForm((previous) => ({
                            ...previous,
                            vpsHostId: null,
                            clearVpsHost: true,
                            vpsHostName: undefined,
                            vpsHostOrigin: undefined,
                          }));
                          return;
                        }
                        const host = vpsOptions.find((item) => String(item.id) === String(selectedKey));
                        if (!host) return;
                        setForm((previous) => ({
                          ...previous,
                          vpsHostId: host.id,
                          clearVpsHost: false,
                          vpsHostName: host.name.replace('（历史关联）', ''),
                          vpsHostOrigin: host.origin,
                          remoteAddr: previous.remoteAddr.trim() ? previous.remoteAddr : formatVpsTargetAddress(host),
                        }));
                      }}
                      variant="bordered"
                      description={
                        selectedVpsHost
                          ? `已关联 ${selectedVpsHost.name}；请在目标地址中补全该 VPS 上服务的端口。`
                          : form.vpsHostId !== null
                            ? '该 VPS 已从托管列表移除，历史关联会保留；可改选可用 VPS 或选择不关联。'
                            : '可选择自己托管或管理员分配的 VPS。关联会记录在转发中，管理员可统一查看和管理。'
                      }
                    >
                      {vpsOptions.map((host) => (
                        <SelectItem key={String(host.id)} textValue={host.id === 0 ? host.name : `${host.name} · ${vpsOriginLabel(host.origin)}`}>
                          {host.id === 0 ? host.name : <>{host.name} · {vpsOriginLabel(host.origin)}{host.host ? ` · ${host.host}` : ''}</>}
                        </SelectItem>
                      ))}
                    </Select>}

                    <Select
                      label={isAdministrator ? '选择隧道' : '选择已授权隧道'}
                      placeholder="请选择关联的隧道"
                      selectedKeys={form.tunnelId !== null ? [String(form.tunnelId)] : []}
                      onSelectionChange={(keys) => {
                        if (keys !== 'all') {
                          const selectedKey = Array.from(keys)[0];
                          if (selectedKey !== undefined) {
                            handleTunnelChange(String(selectedKey));
                          }
                        }
                      }}
                      isInvalid={!!errors.tunnelId}
                      errorMessage={errors.tunnelId}
                      variant="bordered"
                      description={
                        isAdministrator
                          ? '管理员可管理任意隧道；保存时仍会按照该转发归属用户的权限、配额和限速进行校验。'
                          : '这里只显示管理员已分配给你的隧道；入口地址、端口范围、流量配额和限速均按该授权执行。'
                      }
                    >
                      {tunnels.map((tunnel) => (
                        <SelectItem key={String(tunnel.id)} textValue={`${tunnel.name} · ${assignedEntryAddress(tunnel, isAdministrator) || UNASSIGNED_ENTRY_ADDRESS}`}>
                          {tunnel.name} · {assignedEntryAddress(tunnel, isAdministrator) || UNASSIGNED_ENTRY_ADDRESS}
                        </SelectItem>
                      ))}
                    </Select>

                    {selectedTunnel && (
                      <Input
                        label="你的入口地址"
                        value={assignedEntryAddress(selectedTunnel, isAdministrator) || UNASSIGNED_ENTRY_ADDRESS}
                        isReadOnly
                        variant="flat"
                        description={
                          !assignedEntryAddress(selectedTunnel, isAdministrator)
                            ? '请联系管理员检查该隧道的入口域名分配。'
                            : selectedTunnel.entryAddressMode === 'CUSTOM'
                            ? '管理员为你指定的解析域名；新建后的转发会使用同一入口端口。'
                            : selectedTunnel.entryAddressMode === 'DEFAULT'
                              ? '该隧道的默认解析域名；新建后的转发会使用同一入口端口。'
                              : '使用当前授权允许的入口地址。'
                        }
                      />
                    )}
                    
                    <Input
                      label="入口端口"
                      placeholder="留空随机分配"
                      type="number"
                      value={form.inPort?.toString() || ''}
                      onChange={(e) => setForm(prev => ({ 
                        ...prev, 
                        inPort: e.target.value ? parseInt(e.target.value) : null 
                      }))}
                      isInvalid={!!errors.inPort}
                      errorMessage={errors.inPort}
                      variant="bordered"
                      description={
                        selectedTunnel && selectedTunnel.inNodePortSta && selectedTunnel.inNodePortEnd
                          ? `允许范围: ${selectedTunnel.inNodePortSta}-${selectedTunnel.inNodePortEnd}`
                          : '留空将从节点端口范围随机分配未占用端口'
                      }
                    />
                    
                    <Textarea
                      label={selectedVpsHost ? `目标地址 · ${selectedVpsHost.name}` : '目标地址'}
                      placeholder={customer ? '填写公网 IP 和端口，每行一个' : '填写 IP 或域名和端口，每行一个'}
                      value={form.remoteAddr}
                      onChange={(e) => setForm(prev => ({ ...prev, remoteAddr: e.target.value }))}
                      isInvalid={!!errors.remoteAddr}
                      errorMessage={errors.remoteAddr}
                      variant="bordered"
                      description={
                        selectedVpsHost
                          ? `已关联 ${selectedVpsHost.name}：填写该 VPS 上实际服务的 IP/域名和端口；支持多个地址（每行一个）。`
                          : customer ? '支持公网 IPv4:端口 或 [IPv6]:端口。' : '格式为 IP:端口 或 域名:端口，IPv6 地址请加方括号。'
                      }
                      minRows={3}
                      maxRows={6}
                    />
                    
                    {getAddressCount(form.remoteAddr) > 1 && <div className="space-y-2">
                      <fieldset aria-describedby="forward-outbound-health" className="min-w-0">
                        <legend className="mb-2 text-sm font-medium">出站模式</legend>
                        <div className="grid grid-cols-2 gap-2">
                          {[
                            ['fifo', '故障转移', '按顺序选第一个正常目标'],
                            ['round', '负载均衡', '依次分配新连接'],
                            ['rand', '随机', '随机选择正常目标'],
                            ['hash', 'IP 哈希', '按来源 IP 分配'],
                          ].map(([strategy, title, description]) => <label key={strategy}
                            className={`flex min-w-0 cursor-pointer items-start gap-2 rounded-xl border px-2.5 py-2.5 ${form.strategy === strategy ? 'border-primary bg-primary-50' : 'border-default-200'}`}>
                            <input name="forward-outbound-mode" type="radio" value={strategy} checked={form.strategy === strategy}
                              className="mt-0.5 size-4 shrink-0 accent-primary" disabled={submitLoading}
                              onChange={() => setForm(previous => ({ ...previous, strategy }))}/>
                            <span className="min-w-0">
                              <strong className="block text-sm font-medium">{title}</strong>
                              <span className="block text-xs text-default-600">{description}</span>
                            </span>
                          </label>)}
                        </div>
                      </fieldset>
                      <p id="forward-outbound-health" className="text-xs text-default-500">新版节点每 10 秒探测一次 TCP。连续失败 3 次后，各模式均暂停向该目标发送新 TCP 连接，连续成功 2 次后恢复。</p>
                    </div>}

                    <details className="console-advanced-options">
                      <summary>高级设置 <span>出口网卡 · Proxy Protocol</span></summary>
                      <div className="space-y-4 pt-4">
                    <div className="rounded-lg border border-divider p-3 space-y-3">
                      <Switch
                        isSelected={form.proxyProtocol !== 0}
                        onValueChange={enabled => setForm(previous => ({ ...previous, proxyProtocol: enabled ? 1 : 0 }))}
                        isDisabled={submitLoading}
                        size="sm"
                      >发送 Proxy Protocol</Switch>
                      <p className="text-xs text-default-500">{PROXY_PROTOCOL_DESCRIPTION}</p>
                      {form.proxyProtocol !== 0 && (
                        <Select
                          label="Proxy Protocol 版本"
                          selectedKeys={[String(form.proxyProtocol)]}
                          disallowEmptySelection
                          isDisabled={submitLoading}
                          onSelectionChange={keys => {
                            const key = Array.from(keys)[0];
                            if (key === '1' || key === '2') setForm(previous => ({ ...previous, proxyProtocol: parseProxyProtocol(key) }));
                          }}
                          variant="bordered"
                        >
                          <SelectItem key="1">PROXY v1 · 文本格式</SelectItem>
                          <SelectItem key="2">PROXY v2 · 记录入口</SelectItem>
                          <SelectItem key="3">PROXY v2 · 来源兼容</SelectItem>
                        </Select>
                      )}
                    </div>

                    <Input
                      label="出口网卡名或IP"
                      placeholder="请输入出口网卡名或IP"
                      value={form.interfaceName}
                      onChange={(e) => setForm(prev => ({ ...prev, interfaceName: e.target.value }))}
                      isInvalid={!!errors.interfaceName}
                      errorMessage={errors.interfaceName}
                      variant="bordered"
                      description="用于多IP服务器指定使用那个IP请求远程地址，不懂的默认为空就行"
                    />
                    
                      </div>
                    </details>
                  </div>
                </ModalBody>
                <ModalFooter>
                  <Button variant="light" onPress={onClose}>
                    取消
                  </Button>
                  <Button 
                    color="primary" 
                    onPress={handleSubmit}
                    isLoading={submitLoading}
                  >
                    {isEdit ? '保存修改' : '创建转发'}
                  </Button>
                </ModalFooter>
              </>
            )}
          </ModalContent>
        </Modal>

        {/* 删除确认模态框 */}
        <Modal 
          isOpen={deleteModalOpen}
          onOpenChange={setDeleteModalOpen}
          size="2xl"
        scrollBehavior="outside"
        backdrop="blur"
        placement="center"
        >
          <ModalContent>
            {(onClose) => (
              <>
                <ModalHeader className="flex flex-col gap-1">
                  <h2 className="text-lg font-bold text-danger">确认删除</h2>
                </ModalHeader>
                <ModalBody>
                  <p className="text-default-600">
                    确定要删除转发 <span className="font-semibold text-foreground">"{forwardToDelete?.name}"</span> 吗？
                  </p>
                  <p className="text-small text-default-500 mt-2">
                    此操作无法撤销，删除后该转发将永久消失。
                  </p>
                </ModalBody>
                <ModalFooter>
                  <Button variant="light" onPress={onClose}>
                    取消
                  </Button>
                  <Button 
                    color="danger" 
                    onPress={confirmDelete}
                    isLoading={deleteLoading}
                  >
                    确认删除
                  </Button>
                </ModalFooter>
              </>
            )}
          </ModalContent>
        </Modal>

        {/* 地址列表弹窗 */}
        <Modal isOpen={addressModalOpen} onClose={() => setAddressModalOpen(false)} size="lg" scrollBehavior="outside">
          <ModalContent>
            <ModalHeader className="text-base">{addressModalTitle}</ModalHeader>
            <ModalBody className="pb-6">
              <div className="mb-4 text-right">
                <Button size="sm" onClick={copyAllAddresses}>
                  复制
                </Button>
              </div>
              
              <div className="space-y-2 max-h-60 overflow-y-auto">
                {addressList.map((item) => (
                  <div key={item.id} className="flex justify-between items-center p-3 border border-default-200 dark:border-default-100 rounded-lg">
                    <code className="text-sm flex-1 mr-3 text-foreground">{item.address}</code>
                    <Button
                      size="sm"
                      variant="light"
                      isLoading={item.copying}
                      onClick={() => copyAddress(item)}
                    >
                      复制
                    </Button>
                  </div>
                ))}
              </div>
            </ModalBody>
          </ModalContent>
        </Modal>

        {/* 导出数据模态框 */}
        <Modal 
          isOpen={exportModalOpen} 
          onClose={() => {
            setExportModalOpen(false);
            setSelectedTunnelForExport(null);
            setExportData('');
          }} 
          
          size="2xl"
        scrollBehavior="outside"
        backdrop="blur"
        placement="center"
        >
          <ModalContent>
            <ModalHeader className="flex flex-col gap-1">
              <h2 className="text-xl font-bold">导出转发数据</h2>
              <p className="text-small text-default-500">
                v2 JSON：保留目标地址、名称、入口端口、出口接口、负载策略和 Proxy Protocol。
              </p>
            </ModalHeader>
            <ModalBody className="pb-6">
              <div className="space-y-4">
                <Select
                  label="导出范围"
                  selectedKeys={[exportScope]}
                  onSelectionChange={keys => {
                    const scope = Array.from(keys)[0];
                    if (scope === 'tunnel' || scope === 'filtered') setExportScope(scope);
                  }}
                  disallowEmptySelection
                  variant="bordered"
                >
                  <SelectItem key="tunnel">整条隧道</SelectItem>
                  <SelectItem key="filtered">当前筛选结果（全部分页）</SelectItem>
                </Select>
                {/* 隧道选择 */}
                {exportScope === 'tunnel' && <div>
                  <Select
                    label="选择导出隧道"
                    placeholder="请选择要导出的隧道"
                    selectedKeys={selectedTunnelForExport ? [selectedTunnelForExport.toString()] : []}
                    onSelectionChange={(keys) => {
                      const selectedKey = Array.from(keys)[0] as string;
                      setSelectedTunnelForExport(selectedKey ? parseInt(selectedKey) : null);
                    }}
                    variant="bordered"
                    isRequired
                  >
                    {tunnels.map((tunnel) => (
                      <SelectItem key={tunnel.id.toString()} textValue={tunnel.name}>
                        {tunnel.name}
                      </SelectItem>
                    ))}
                  </Select>
                </div>}

                <p className="text-small text-default-600" role="status">
                  {exportScope === 'filtered'
                    ? `当前筛选结果 ${exportCandidateCount} 条，包含所有分页。`
                    : selectedTunnelForExport ? `所选隧道共 ${exportCandidateCount} 条，不受列表搜索或状态筛选影响。` : '请选择要导出的隧道。'}
                </p>
                <p className="text-tiny text-default-500">导入时将在所选隧道创建规则；VPS 绑定和暂停状态不随文件迁移。</p>

                {/* 导出按钮和数据 */}
                {exportData && (
                  <div className="flex flex-wrap gap-2 items-center">
                    <Button 
                      color="primary" 
                      size="sm" 
                      onPress={executeExport}
                      isLoading={exportLoading}
                      isDisabled={exportCandidateCount === 0}
                      startContent={
                        <svg className="w-4 h-4" fill="currentColor" viewBox="0 0 20 20">
                          <path fillRule="evenodd" d="M3 17a1 1 0 011-1h12a1 1 0 110 2H4a1 1 0 01-1-1zM6.293 6.707a1 1 0 010-1.414l3-3a1 1 0 011.414 0l3 3a1 1 0 01-1.414 1.414L11 5.414V13a1 1 0 11-2 0V5.414L7.707 6.707a1 1 0 01-1.414 0z" clipRule="evenodd" />
                        </svg>
                      }
                    >
                      重新生成
                    </Button>
                    <Button 
                      color="secondary" 
                      size="sm" 
                      onPress={copyExportData}
                      startContent={
                        <svg className="w-4 h-4" fill="currentColor" viewBox="0 0 20 20">
                          <path d="M8 3a1 1 0 011-1h2a1 1 0 110 2H9a1 1 0 01-1-1z" />
                          <path d="M6 3a2 2 0 00-2 2v11a2 2 0 002 2h8a2 2 0 002-2V5a2 2 0 00-2-2 3 3 0 01-3 3H9a3 3 0 01-3-3z" />
                        </svg>
                      }
                    >
                      复制
                    </Button>
                    <Button color="primary" variant="flat" size="sm" onPress={downloadExportData} startContent={<ConsoleIcon name="download" size={16}/>}>下载 JSON</Button>
                    <span className="text-tiny text-default-500">已生成 {exportedCount} 条</span>
                  </div>
                )}

                {/* 初始导出按钮 */}
                {!exportData && (
                  <div className="text-right">
                    <Button 
                      color="primary" 
                      size="sm" 
                      onPress={executeExport}
                      isLoading={exportLoading}
                      isDisabled={exportCandidateCount === 0}
                      startContent={
                        <svg className="w-4 h-4" fill="currentColor" viewBox="0 0 20 20">
                          <path fillRule="evenodd" d="M3 17a1 1 0 011-1h12a1 1 0 110 2H4a1 1 0 01-1-1zM6.293 6.707a1 1 0 010-1.414l3-3a1 1 0 011.414 0l3 3a1 1 0 01-1.414 1.414L11 5.414V13a1 1 0 11-2 0V5.414L7.707 6.707a1 1 0 01-1.414 0z" clipRule="evenodd" />
                        </svg>
                      }
                    >
                      生成导出数据
                    </Button>
                  </div>
                )}

                {/* 导出数据显示 */}
                {exportData && (
                  <div className="relative">
                    <Textarea
                      aria-label="转发导出 JSON"
                      value={exportData}
                      readOnly
                      variant="bordered"
                      minRows={10}
                      maxRows={20}
                      className="font-mono text-sm"
                      classNames={{
                        input: "font-mono text-sm"
                      }}
                      placeholder="暂无数据"
                    />
                  </div>
                )}
              </div>
            </ModalBody>
            <ModalFooter>
              <Button 
                variant="light" 
                onPress={() => setExportModalOpen(false)}
              >
                关闭
              </Button>
            </ModalFooter>
          </ModalContent>
        </Modal>

        {/* 导入数据模态框 */}
        <Modal 
          isOpen={importModalOpen} 
          onClose={() => setImportModalOpen(false)} 
          
          size="2xl"
        scrollBehavior="outside"
        backdrop="blur"
        placement="center"
        >
          <ModalContent>
            <ModalHeader className="flex flex-col gap-1">
              <h2 className="text-xl font-bold">导入转发数据</h2>
              <p className="text-small text-default-500">
                推荐使用本面板导出的 v2 JSON 文件；仍兼容旧格式：目标地址|转发名称|入口端口，每行一个
              </p>
              <p className="text-small text-default-400">
                v2 会保留出口接口、负载策略和 Proxy Protocol；旧记录未指定的出口接口保持自动选择，Proxy Protocol 默认关闭。旧格式的第 4 列仍会忽略。目标地址支持域名/IPv4:端口及 [IPv6]:端口，多个地址可用逗号分隔；重复记录会被安全跳过。
              </p>
            </ModalHeader>
            <ModalBody className="pb-6">
              <div className="space-y-4">
                {/* 隧道选择 */}
                <div>
                  <Select
                    label="选择导入隧道"
                    placeholder="请选择要导入的隧道"
                    selectedKeys={selectedTunnelForImport ? [selectedTunnelForImport.toString()] : []}
                    onSelectionChange={(keys) => {
                      const selectedKey = Array.from(keys)[0] as string;
                      setSelectedTunnelForImport(selectedKey ? parseInt(selectedKey) : null);
                    }}
                    variant="bordered"
                    isRequired
                  >
                    {tunnels.map((tunnel) => (
                      <SelectItem key={tunnel.id.toString()} textValue={tunnel.name}>
                        {tunnel.name}
                      </SelectItem>
                    ))}
                  </Select>
                </div>

                {/* 输入区域 */}
                <div>
                  <Textarea
                    label="导入数据"
                    placeholder="粘贴 v2 JSON，或旧格式：目标地址|转发名称|入口端口"
                    value={importData}
                    onChange={(e) => setImportData(e.target.value)}
                    variant="flat"
                    minRows={8}
                    maxRows={12}
                    classNames={{
                      input: "font-mono text-sm"
                    }}
                  />

                
                </div>

                {/* 导入结果 */}
                {importResults.length > 0 && (
                  <div>
                    <div className="flex items-center justify-between mb-2">
                      <h3 className="text-base font-semibold">导入结果</h3>
                      <div className="flex items-center gap-2">
                        <span className="text-xs text-default-500">
                          成功：{importResults.filter(r => r.success).length} / 
                          总计：{importResults.length}
                        </span>
                      </div>
                    </div>
                    
                    <div className="max-h-40 overflow-y-auto space-y-1" style={{
                      scrollbarWidth: 'thin',
                      scrollbarColor: 'rgb(156 163 175) transparent'
                    }}>
                      {importResults.map((result, index) => (
                        <div 
                          key={index} 
                          className={`p-2 rounded border ${
                            result.success 
                              ? 'bg-success-50 dark:bg-success-100/10 border-success-200 dark:border-success-300/20' 
                              : 'bg-danger-50 dark:bg-danger-100/10 border-danger-200 dark:border-danger-300/20'
                          }`}
                        >
                          <div className="flex items-center gap-2">
                            {result.success ? (
                              <svg className="w-3 h-3 text-success-600 flex-shrink-0" fill="currentColor" viewBox="0 0 20 20">
                                <path fillRule="evenodd" d="M16.707 5.293a1 1 0 010 1.414l-8 8a1 1 0 01-1.414 0l-4-4a1 1 0 011.414-1.414L8 12.586l7.293-7.293a1 1 0 011.414 0z" clipRule="evenodd" />
                              </svg>
                            ) : (
                              <svg className="w-3 h-3 text-danger-600 flex-shrink-0" fill="currentColor" viewBox="0 0 20 20">
                                <path fillRule="evenodd" d="M4.293 4.293a1 1 0 011.414 0L10 8.586l4.293-4.293a1 1 0 111.414 1.414L11.414 10l4.293 4.293a1 1 0 01-1.414 1.414L10 11.414l-4.293 4.293a1 1 0 01-1.414-1.414L8.586 10 4.293 5.707a1 1 0 010-1.414z" clipRule="evenodd" />
                              </svg>
                            )}
                            <div className="flex-1 min-w-0">
                              <div className="flex items-center gap-2 mb-0.5">
                                <span className={`text-xs font-medium ${
                                  result.success ? 'text-success-700 dark:text-success-300' : 'text-danger-700 dark:text-danger-300'
                                }`}>
                                  {result.success ? '成功' : '失败'}
                                </span>
                                <span className="text-xs text-default-500">|</span>
                                <code className="text-xs font-mono text-default-600 truncate">{result.line}</code>
                              </div>
                              <div className={`text-xs ${
                                result.success ? 'text-success-600 dark:text-success-400' : 'text-danger-600 dark:text-danger-400'
                              }`}>
                                {result.message}
                              </div>
                            </div>
                          </div>
                        </div>
                      ))}
                    </div>
                  </div>
                )}
              </div>
            </ModalBody>
            <ModalFooter>
              <Button 
                variant="light" 
                onPress={() => setImportModalOpen(false)}
              >
                关闭
              </Button>
              <Button 
                color="warning" 
                onPress={executeImport}
                isLoading={importLoading}
                isDisabled={!importData.trim() || !selectedTunnelForImport}
              >
                开始导入
              </Button>
            </ModalFooter>
          </ModalContent>
        </Modal>

        {/* 隧道一键 PING 结果：只从具体隧道的展开区发起 */}
        <Modal
          isOpen={tunnelPingModalOpen}
          onOpenChange={(open) => {
            if (open) {
              setTunnelPingModalOpen(true);
            } else {
              closeTunnelPingModal();
            }
          }}
          size="3xl"
          scrollBehavior="inside"
          backdrop="blur"
          placement="center"
          isDismissable
          isKeyboardDismissDisabled={false}
        >
          <ModalContent>
            {(onClose) => (
              <>
                <ModalHeader className="flex flex-col gap-1">
                  <h2 className="text-xl font-bold">隧道一键 PING</h2>
                  <p className="text-small font-normal text-default-500">
                    {tunnelPingSummary?.tunnelName || '正在准备检测'}
                  </p>
                </ModalHeader>
                <ModalBody>
                  <Alert color="primary" variant="flat" title="检测范围" description={TCP_DIAGNOSIS_NOTICE} />
                  {tunnelPingSummary && (
                    <div className="grid grid-cols-3 gap-2">
                      <Card className="border border-divider shadow-none">
                        <CardBody className="items-center gap-0 py-3">
                          <span className="text-xl font-semibold">{tunnelPingSummary.totalForwards}</span>
                          <span className="text-tiny text-default-500">全部转发</span>
                        </CardBody>
                      </Card>
                      <Card className="border border-success/30 shadow-none">
                        <CardBody className="items-center gap-0 py-3">
                          <span className="text-xl font-semibold text-success">{tunnelPingSummary.successfulForwards}</span>
                          <span className="text-tiny text-default-500">TCP 连通</span>
                        </CardBody>
                      </Card>
                      <Card className="border border-danger/30 shadow-none">
                        <CardBody className="items-center gap-0 py-3">
                          <span className="text-xl font-semibold text-danger">{tunnelPingSummary.failedForwards}</span>
                          <span className="text-tiny text-default-500">TCP 未连通</span>
                        </CardBody>
                      </Card>
                    </div>
                  )}

                  {tunnelPingSummary && (
                    <div className="flex items-center gap-2 rounded-lg bg-primary-50 px-3 py-2 text-small text-primary dark:bg-primary-100/10">
                      {tunnelPingLoading && <Spinner size="sm" color="primary" />}
                      <span>{diagnosisProgressText(tunnelPingSummary, tunnelPingLoading)}{tunnelPingLoading && '；关闭将请求取消剩余检测'}</span>
                    </div>
                  )}
                  {tunnelDiagnosis.error && <Alert color="warning" variant="flat" title="进度提示" description={tunnelDiagnosis.error} />}
                  {tunnelPingSummary?.message && <Alert color="warning" variant="flat" title="任务说明" description={tunnelPingSummary.message} />}

                  {tunnelPingSummary?.forwards.length ? (
                    <div className="space-y-3 pb-1">
                      {tunnelPingSummary.forwards.map((forward) => (
                        <Card
                          key={forward.forwardId}
                          className={`border shadow-none ${forward.success ? 'border-success/40' : 'border-danger/40'}`}
                        >
                          <CardHeader className="items-start justify-between gap-3 pb-2">
                            <div className="min-w-0">
                              <h3 className="truncate text-base font-semibold">{forward.forwardName}</h3>
                              <code className="block truncate text-tiny text-default-500" title={forward.remoteAddress}>
                                {forward.remoteAddress || '-'}
                              </code>
                            </div>
                            <Chip color={forward.success ? 'success' : 'danger'} variant="flat" size="sm">
                                  {forward.success ? 'TCP 连通' : forward.outcome && forward.outcome !== 'failed' ? '未检测' : 'TCP 未连通'}
                            </Chip>
                          </CardHeader>
                          <CardBody className="gap-2 pt-0">
                            {proxyProtocolDiagnosisNotice(forward.proxyProtocol ?? forwards.find(rule => rule.id === forward.forwardId)?.proxyProtocol) && (
                              <p className="text-small text-warning">{proxyProtocolDiagnosisNotice(forward.proxyProtocol ?? forwards.find(rule => rule.id === forward.forwardId)?.proxyProtocol)}</p>
                            )}
                            {forward.results.length ? forward.results.map((result, index) => (
                              <div key={`${forward.forwardId}-${index}`} className="flex items-center justify-between gap-3 rounded-medium bg-default-100 px-3 py-2 dark:bg-default-50/10">
                                <span className="min-w-0 truncate text-small">{result.description}</span>
                                <span className={`shrink-0 text-tiny font-medium ${result.success ? 'text-success' : 'text-danger'}`}>
                                  {result.success
                                    ? `${result.averageTime?.toFixed(0) ?? '-'} ms · ${result.packetLoss?.toFixed(0) ?? '-'}% 连接失败`
                                    : '连接失败'}
                                </span>
                              </div>
                            )) : (
                              <Alert color={forward.outcome && forward.outcome !== 'failed' ? 'warning' : 'danger'} variant="flat" title={forward.outcome && forward.outcome !== 'failed' ? '未完成原因' : '检测失败'} description={forward.message || '未返回有效检测数据'} />
                            )}
                            {!forward.success && forward.results.length > 0 && forward.message && (
                              <p className="text-tiny text-danger">{forward.message}</p>
                            )}
                          </CardBody>
                        </Card>
                      ))}
                    </div>
                  ) : !tunnelPingLoading ? (
                    <div className="py-12 text-center text-small text-default-500">暂无检测结果</div>
                  ) : null}
                </ModalBody>
                <ModalFooter>
                  {tunnelPingLoading && tunnelPingSummary?.taskId && (
                    <Button color="warning" variant="flat" isLoading={tunnelDiagnosis.cancelling} onPress={() => void tunnelDiagnosis.cancel()}>取消剩余检测</Button>
                  )}
                  <Button variant="light" onPress={onClose}>
                    {tunnelPingLoading ? '取消并关闭' : '关闭'}
                  </Button>
                </ModalFooter>
              </>
            )}
          </ModalContent>
        </Modal>

        {/* 单条转发诊断结果模态框 */}
        <Modal 
          isOpen={diagnosisModalOpen}
          onOpenChange={setDiagnosisModalOpen}
          
          size="2xl"
        scrollBehavior="outside"
        backdrop="blur"
        placement="center"
        >
          <ModalContent>
            {(onClose) => (
              <>
                <ModalHeader className="flex flex-col gap-1">
                  <h2 className="text-xl font-bold">转发诊断结果</h2>
                  {currentDiagnosisForward && (
                    <div className="flex items-center gap-2 min-w-0">
                      <span className="text-small text-default-500 truncate flex-1 min-w-0">{currentDiagnosisForward.name}</span>
                      <Chip 
                        color="primary"
                        variant="flat" 
                        size="sm"
                        className="flex-shrink-0"
                      >
                        转发服务
                      </Chip>
                    </div>
                  )}
                </ModalHeader>
                <ModalBody>
                  <Alert color="primary" variant="flat" title="检测范围" description={TCP_DIAGNOSIS_NOTICE} />
                  {proxyProtocolDiagnosisNotice(diagnosisResult?.proxyProtocol ?? currentDiagnosisForward?.proxyProtocol) && (
                    <p className="text-small text-warning">{proxyProtocolDiagnosisNotice(diagnosisResult?.proxyProtocol ?? currentDiagnosisForward?.proxyProtocol)}</p>
                  )}
                  {diagnosisLoading ? (
                    <div className="flex items-center justify-center py-16">
                      <div className="flex items-center gap-3">
                        <Spinner size="sm" />
                        <span className="text-default-600">正在诊断转发连接...</span>
                      </div>
                    </div>
                  ) : diagnosisResult ? (
                    <div className="space-y-4">
                      {diagnosisResult.results.map((result, index) => {
                        const quality = getQualityDisplay(result.averageTime, result.packetLoss);
                        
                        return (
                          <Card key={index} className={`shadow-sm border ${result.success ? 'border-success' : 'border-danger'}`}>
                            <CardHeader className="pb-2">
                              <div className="flex items-center justify-between w-full">
                                <div>
                                  <h3 className="text-lg font-semibold text-foreground">{result.description}</h3>
                                  <div className="flex items-center gap-2 mt-1">
                                    <span className="text-small text-default-500">节点: {result.nodeName}</span>
                                    <Chip 
                                      color={result.success ? 'success' : 'danger'} 
                                      variant="flat" 
                                      size="sm"
                                    >
                                      {result.success ? 'TCP 连通' : 'TCP 未连通'}
                                    </Chip>
                                  </div>
                                </div>
                              </div>
                            </CardHeader>
                            
                            <CardBody className="pt-0">
                              {result.success ? (
                                <div className="space-y-3">
                                  <div className="grid grid-cols-3 gap-4">
                                    <div className="text-center">
                                      <div className="text-2xl font-bold text-primary">{result.averageTime?.toFixed(0)}</div>
                                      <div className="text-small text-default-500">平均延迟(ms)</div>
                                    </div>
                                    <div className="text-center">
                                      <div className="text-2xl font-bold text-warning">{result.packetLoss?.toFixed(1)}</div>
                                      <div className="text-small text-default-500">连接失败率(%)</div>
                                    </div>
                                    <div className="text-center">
                                      {quality && (
                                        <>
                                          <Chip color={quality.color as any} variant="flat" size="lg">
                                            {quality.text}
                                          </Chip>
                                          <div className="text-small text-default-500 mt-1">连接质量</div>
                                        </>
                                      )}
                                    </div>
                                  </div>
                                  <div className="text-small text-default-500 flex items-center gap-1">
                                    <span className="flex-shrink-0">目标地址:</span>
                                    <code className="font-mono truncate min-w-0" title={`${result.targetIp}${result.targetPort ? ':' + result.targetPort : ''}`}>
                                      {result.targetIp}{result.targetPort ? ':' + result.targetPort : ''}
                                    </code>
                                  </div>
                                </div>
                              ) : (
                                <div className="space-y-2">
                                  <div className="text-small text-default-500 flex items-center gap-1">
                                    <span className="flex-shrink-0">目标地址:</span>
                                    <code className="font-mono truncate min-w-0" title={`${result.targetIp}${result.targetPort ? ':' + result.targetPort : ''}`}>
                                      {result.targetIp}{result.targetPort ? ':' + result.targetPort : ''}
                                    </code>
                                  </div>
                                  <Alert
                                    color="danger"
                                    variant="flat"
                                    title="错误详情"
                                    description={result.message}
                                  />
                                </div>
                              )}
                            </CardBody>
                          </Card>
                        );
                      })}
                    </div>
                  ) : (
                    <div className="text-center py-16">
                      <div className="w-16 h-16 bg-default-100 rounded-full flex items-center justify-center mx-auto mb-4">
                        <svg className="w-8 h-8 text-default-400" fill="none" stroke="currentColor" viewBox="0 0 24 24">
                          <path strokeLinecap="round" strokeLinejoin="round" strokeWidth={1.5} d="M9.75 9.75l4.5 4.5m0-4.5l-4.5 4.5M21 12a9 9 0 11-18 0 9 9 0 0118 0z" />
                        </svg>
                      </div>
                      <h3 className="text-lg font-semibold text-foreground">暂无诊断数据</h3>
                    </div>
                  )}
                </ModalBody>
                <ModalFooter>
                  <Button variant="light" onPress={onClose}>
                    关闭
                  </Button>
                  {currentDiagnosisForward && (
                    <Button 
                      color="primary" 
                      onPress={() => handleDiagnose(currentDiagnosisForward)}
                      isLoading={diagnosisLoading}
                    >
                      重新诊断
                    </Button>
                  )}
                </ModalFooter>
              </>
            )}
          </ModalContent>
        </Modal>
      </div>
    
  );
}
