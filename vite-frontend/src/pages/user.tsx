import { useState, useEffect } from 'react';
import { Button } from "@heroui/button";
import { Card, CardBody, CardHeader } from "@heroui/card";
import { Input } from "@heroui/input";
import { 
  Table, 
  TableHeader, 
  TableColumn, 
  TableBody, 
  TableRow, 
  TableCell 
} from "@heroui/table";
import { 
  Modal, 
  ModalContent, 
  ModalHeader, 
  ModalBody, 
  ModalFooter,
  useDisclosure 
} from "@heroui/modal";
import { Chip } from "@heroui/chip";
import { RadioGroup, Radio } from "@heroui/radio";
import { Spinner } from "@heroui/spinner";
import { Pagination } from "@heroui/pagination";

import toast from 'react-hot-toast';
import { 
  User, 
  UserForm, 
  UserTunnel, 
  UserTunnelForm, 
  Tunnel, 
  TunnelEntryDomain,
  Pagination as PaginationType 
} from '@/types';
import {
  getAllUsers,
  createUser,
  updateUser,
  deleteUser,
  getTunnelList,
  assignUserTunnel,
  getUserTunnelList,
  removeUserTunnel,
  updateUserTunnel,
  getTunnelEntryDomains,
} from '@/api';
import { SearchIcon, EditIcon, DeleteIcon, UserIcon, SettingsIcon } from '@/components/icons';
import { ConsoleIcon } from '@/components/console-ui';
import { generateUserPassword } from '@/utils/user-password';

// 获取用户状态（根据status字段）
const getUserStatus = (user: User) => {
  if (user.status === 1) {
    return { color: 'success' as const, text: '正常' };
  } else {
    return { color: 'danger' as const, text: '禁用' };
  }
};

export default function UserPage() {
  // 状态管理
  const [users, setUsers] = useState<User[]>([]);
  const [loading, setLoading] = useState(false);
  const [searchInput, setSearchInput] = useState('');
  const [searchKeyword, setSearchKeyword] = useState('');
  const [pagination, setPagination] = useState<PaginationType>({
    current: 1,
    size: 10,
    total: 0
  });

  // 用户表单相关状态
  const { isOpen: isUserModalOpen, onOpen: onUserModalOpen, onClose: onUserModalClose } = useDisclosure();
  const [isEdit, setIsEdit] = useState(false);
  const [userForm, setUserForm] = useState<UserForm>({
    user: '',
    pwd: '',
    status: 1,
  });
  const [userFormLoading, setUserFormLoading] = useState(false);
  const [passwordVisible, setPasswordVisible] = useState(false);

  const closeUserModal = () => {
    onUserModalClose();
    setPasswordVisible(false);
    setUserForm(previous => ({ ...previous, pwd: '' }));
  };

  const newPassword = () => {
    try {
      return generateUserPassword();
    } catch {
      toast.error('无法自动生成密码，请手动输入');
      return '';
    }
  };

  const copyUserPassword = async () => {
    if (!userForm.pwd) return;
    try {
      await navigator.clipboard.writeText(userForm.pwd);
      toast.success('密码已复制');
    } catch {
      setPasswordVisible(true);
      toast.error('复制失败，请手动复制密码');
    }
  };

  // 隧道权限管理相关状态
  const { isOpen: isTunnelModalOpen, onOpen: onTunnelModalOpen, onClose: onTunnelModalClose } = useDisclosure();
  const [currentUser, setCurrentUser] = useState<User | null>(null);
  const [userTunnels, setUserTunnels] = useState<UserTunnel[]>([]);
  const [tunnelListLoading, setTunnelListLoading] = useState(false);  

  // 分配新隧道权限相关状态
  const [tunnelForm, setTunnelForm] = useState<UserTunnelForm>({
    tunnelId: null,
    entryAddressMode: 'NONE',
    entryDomainId: null
  });
  const [assignLoading, setAssignLoading] = useState(false);
  const [assignEntryDomains, setAssignEntryDomains] = useState<TunnelEntryDomain[]>([]);
  const [assignEntryDomainsLoading, setAssignEntryDomainsLoading] = useState(false);

  // 编辑隧道权限相关状态
  const { isOpen: isEditTunnelModalOpen, onOpen: onEditTunnelModalOpen, onClose: onEditTunnelModalClose } = useDisclosure();
  const [editTunnelForm, setEditTunnelForm] = useState<UserTunnel | null>(null);
  const [editTunnelLoading, setEditTunnelLoading] = useState(false);
  const [editEntryDomains, setEditEntryDomains] = useState<TunnelEntryDomain[]>([]);
  const [editEntryDomainsLoading, setEditEntryDomainsLoading] = useState(false);

  // 删除确认相关状态
  const { isOpen: isDeleteModalOpen, onOpen: onDeleteModalOpen, onClose: onDeleteModalClose } = useDisclosure();
  const [userToDelete, setUserToDelete] = useState<User | null>(null);
  const [deletingUser, setDeletingUser] = useState(false);

  // 删除隧道权限确认相关状态
  const { isOpen: isDeleteTunnelModalOpen, onOpen: onDeleteTunnelModalOpen, onClose: onDeleteTunnelModalClose } = useDisclosure();
  const [tunnelToDelete, setTunnelToDelete] = useState<UserTunnel | null>(null);

  // 其他数据
  const [tunnels, setTunnels] = useState<Tunnel[]>([]);

  // 生命周期
  useEffect(() => {
    loadTunnels();
  }, []);

  // Debounce only the user-list request. Tunnels are static
  // page data and should not reload for every typed character.
  useEffect(() => {
    const timer = window.setTimeout(() => {
      const keyword = searchInput.trim();
      setSearchKeyword(previous => previous === keyword ? previous : keyword);
      setPagination(previous => previous.current === 1 ? previous : { ...previous, current: 1 });
    }, 300);
    return () => window.clearTimeout(timer);
  }, [searchInput]);

  useEffect(() => {
    loadUsers();
  }, [pagination.current, pagination.size, searchKeyword]);

  // 数据加载函数
  const loadUsers = async () => {
    setLoading(true);
    try {
      const response = await getAllUsers({
        current: pagination.current,
        size: pagination.size,
        keyword: searchKeyword
      });

      if (response.code === 0) {
        const data = response.data || {};
        // Accept the old array response during a rolling backend upgrade, but
        // use the paged shape as soon as the server supports it.
        const records = Array.isArray(data) ? data : (data.records || []);
        setUsers(records);
        setPagination(previous => ({
          ...previous,
          current: Number(Array.isArray(data) ? previous.current : data.current) || previous.current,
          size: Number(Array.isArray(data) ? previous.size : data.size) || previous.size,
          total: Number(Array.isArray(data) ? records.length : data.total) || 0
        }));
      } else {
        toast.error(response.msg || '获取用户列表失败');
      }
    } catch (error) {
      toast.error('获取用户列表失败');
    } finally {
      setLoading(false);
    }
  };

  const loadTunnels = async () => {
    try {
      const response = await getTunnelList();
      if (response.code === 0) {
        setTunnels(response.data || []);
      }
    } catch (error) {
      console.error('获取隧道列表失败:', error);
    }
  };

  const loadUserTunnels = async (userId: number) => {
    setTunnelListLoading(true);
    try {
      const response = await getUserTunnelList({ userId });
      if (response.code === 0) {
        setUserTunnels(response.data || []);
      } else {
        toast.error(response.msg || '获取隧道权限列表失败');
      }
    } catch (error) {
      toast.error('获取隧道权限列表失败');
    } finally {
      setTunnelListLoading(false);
    }
  };

  const loadAssignEntryDomains = async (tunnelId: number) => {
    setAssignEntryDomainsLoading(true);
    try {
      const response = await getTunnelEntryDomains(tunnelId);
      if (response.code === 0) {
        setAssignEntryDomains(response.data || []);
      } else {
        setAssignEntryDomains([]);
        toast.error(response.msg || '获取解析域名失败');
      }
    } catch (error) {
      setAssignEntryDomains([]);
      toast.error('获取解析域名失败');
    } finally {
      setAssignEntryDomainsLoading(false);
    }
  };

  const loadEditEntryDomains = async (tunnelId: number) => {
    setEditEntryDomainsLoading(true);
    try {
      const response = await getTunnelEntryDomains(tunnelId);
      if (response.code === 0) {
        setEditEntryDomains(response.data || []);
      } else {
        setEditEntryDomains([]);
        toast.error(response.msg || '获取解析域名失败');
      }
    } catch (error) {
      setEditEntryDomains([]);
      toast.error('获取解析域名失败');
    } finally {
      setEditEntryDomainsLoading(false);
    }
  };

  // 用户管理操作
  const handleSearch = () => {
    setPagination(prev => ({ ...prev, current: 1 }));
    setSearchKeyword(searchInput.trim());
  };

  const handleAdd = () => {
    setIsEdit(false);
    setPasswordVisible(false);
    setUserForm({
      user: '',
      pwd: newPassword(),
      status: 1,
    });
    onUserModalOpen();
  };

  const handleEdit = (user: User) => {
    setIsEdit(true);
    setPasswordVisible(false);
    setUserForm({
      id: user.id,
      name: user.name,
      user: user.user,
      pwd: '',
      status: user.status,
    });
    onUserModalOpen();
  };

  const handleDelete = (user: User) => {
    setUserToDelete(user);
    onDeleteModalOpen();
  };

  const handleConfirmDelete = async () => {
    if (!userToDelete || deletingUser) return;
    setDeletingUser(true);

    try {
      const response = await deleteUser(userToDelete.id);
      if (response.code === 0) {
        toast.success(response.msg || '账号及所属转发已删除');
        if (users.length === 1 && pagination.current > 1) {
          setPagination(previous => ({ ...previous, current: previous.current - 1 }));
        } else {
          loadUsers();
        }
        onDeleteModalClose();
        setUserToDelete(null);
      } else {
        toast.error(response.msg || '删除失败');
      }
    } catch (error) {
      toast.error('删除失败');
    } finally {
      setDeletingUser(false);
    }
  };

  const handleSubmitUser = async () => {
    if (!userForm.user.trim() || (!userForm.pwd && !isEdit)) {
      toast.error('请填写完整信息');
      return;
    }

    setUserFormLoading(true);
    try {
      const submitData = { ...userForm, user: userForm.user.trim() };

      if (isEdit && !submitData.pwd) {
        delete submitData.pwd;
      }

      const response = isEdit ? await updateUser(submitData) : await createUser(submitData);

      if (response.code === 0) {
        toast.success(isEdit ? '更新成功' : '创建成功');
        closeUserModal();
        loadUsers();
      } else {
        toast.error(response.msg || (isEdit ? '更新失败' : '创建失败'));
      }
    } catch (error) {
      toast.error(isEdit ? '更新失败' : '创建失败');
    } finally {
      setUserFormLoading(false);
    }
  };

  // 隧道权限管理操作
  const handleManageTunnels = (user: User) => {
    setCurrentUser(user);
    setTunnelForm({
      tunnelId: null,
      entryAddressMode: 'NONE',
      entryDomainId: null
    });
    setAssignEntryDomains([]);
    onTunnelModalOpen();
    loadUserTunnels(user.id);
  };

  const handleAssignTunnel = async () => {
    if (!tunnelForm.tunnelId || !currentUser) {
      toast.error('请填写完整信息');
      return;
    }

    setAssignLoading(true);
    try {
      const response = await assignUserTunnel({
        userId: currentUser.id,
        tunnelId: tunnelForm.tunnelId,
        entryAddressMode: tunnelForm.entryAddressMode,
        entryDomainId: tunnelForm.entryDomainId
      });

      if (response.code === 0) {
        toast.success('分配成功');
        setTunnelForm({
          tunnelId: null,
          entryAddressMode: 'NONE',
          entryDomainId: null
        });
        setAssignEntryDomains([]);
        loadUserTunnels(currentUser.id);
      } else {
        toast.error(response.msg || '分配失败');
      }
    } catch (error) {
      toast.error('分配失败');
    } finally {
      setAssignLoading(false);
    }
  };

  const handleEditTunnel = (userTunnel: UserTunnel) => {
    setEditTunnelForm({
      ...userTunnel,
      entryAddressMode: userTunnel.entryAddressMode || 'NONE',
      entryDomainId: userTunnel.entryDomainId ?? null
    });
    setEditEntryDomains([]);
    loadEditEntryDomains(userTunnel.tunnelId);
    onEditTunnelModalOpen();
  };

  const handleUpdateTunnel = async () => {
    if (!editTunnelForm) return;

    setEditTunnelLoading(true);
    try {
      const response = await updateUserTunnel({
        id: editTunnelForm.id,
        status: editTunnelForm.status,
        entryAddressMode: editTunnelForm.entryAddressMode || 'NONE',
        entryDomainId: editTunnelForm.entryDomainId ?? null
      });

      if (response.code === 0) {
        toast.success('权限已更新');
        onEditTunnelModalClose();
        if (currentUser) {
          loadUserTunnels(currentUser.id);
        }
      } else {
        toast.error(response.msg || '更新失败');
      }
    } catch (error) {
      toast.error('更新失败');
    } finally {
      setEditTunnelLoading(false);
    }
  };

  const handleRemoveTunnel = (userTunnel: UserTunnel) => {
    setTunnelToDelete(userTunnel);
    onDeleteTunnelModalOpen();
  };

  const handleConfirmRemoveTunnel = async () => {
    if (!tunnelToDelete) return;

    try {
      const response = await removeUserTunnel({ id: tunnelToDelete.id });
      if (response.code === 0) {
        toast.success('删除成功');
        if (currentUser) {
          loadUserTunnels(currentUser.id);
        }
        onDeleteTunnelModalClose();
        setTunnelToDelete(null);
      } else {
        toast.error(response.msg || '删除失败');
      }
    } catch (error) {
      toast.error('删除失败');
    }
  };

  // 过滤数据
  const availableTunnels = tunnels.filter(
    tunnel => !userTunnels.some(ut => ut.tunnelId === tunnel.id)
  );

  const getEntryAddressLabel = (userTunnel: UserTunnel) => {
    if (userTunnel.entryAddressMode === 'DEFAULT') {
      return userTunnel.entryDomain ? `默认：${userTunnel.entryDomain}` : '默认解析域名';
    }
    if (userTunnel.entryAddressMode === 'CUSTOM') {
      return userTunnel.entryDomain ? `指定：${userTunnel.entryDomain}` : '指定解析域名';
    }
    return userTunnel.originalEntryAddress ? `原始：${userTunnel.originalEntryAddress}` : '原始入口';
  };

  return (

      <div className="px-3 lg:px-6 py-8">
      {/* 页面头部 */}
      <div className="flex flex-col gap-4 mb-6">
        <div className="console-page-heading"><div><h1>用户管理</h1><p>管理账号并分配可用隧道。</p></div></div>

        <div className="flex flex-col sm:flex-row gap-3 items-stretch sm:items-center justify-between">
          <div className="flex items-center gap-3 flex-1 max-w-md">
            <Input
              value={searchInput}
              onChange={(e) => setSearchInput(e.target.value)}
              aria-label="搜索用户名"
              placeholder="搜索用户名"
              startContent={<SearchIcon className="w-4 h-4 text-default-400" />}
              onKeyDown={(e) => e.key === 'Enter' && handleSearch()}
              className="flex-1"
              classNames={{
                base: "bg-default-100",
                input: "bg-transparent",
                inputWrapper: "bg-default-100 border-2 border-default-200 hover:border-default-300 focus-within:border-primary data-[hover=true]:border-default-300"
              }}
            />
            <Button
              onClick={handleSearch}
              variant="solid"
              color="primary"
              isIconOnly
              className="min-h-10 w-10"
            >
              <SearchIcon className="w-4 h-4" />
            </Button>
          </div>

          <Button
              variant="flat"
              color="primary"
              onPress={handleAdd}

            >
              新增
            </Button>
        </div>
      </div>

      {/* 用户列表 */}
      {loading ? (
        <div className="flex items-center justify-center h-64">
          <div className="flex items-center gap-3">
            <Spinner size="sm" />
            <span className="text-default-600">正在加载...</span>
          </div>
        </div>
      ) : users.length === 0 ? (
        <Card className="shadow-sm border border-gray-200 dark:border-gray-700">
          <CardBody className="text-center py-16">
            <div className="flex flex-col items-center gap-4">
              <div className="w-16 h-16 bg-default-100 rounded-full flex items-center justify-center">
                <UserIcon className="w-8 h-8 text-default-400" />
              </div>
              <div>
                <h3 className="text-lg font-semibold text-foreground">暂无用户数据</h3>
                <p className="text-default-500 text-sm mt-1">还没有创建任何用户，点击上方按钮开始创建</p>
              </div>
            </div>
          </CardBody>
        </Card>
      ) : (
        <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4 2xl:grid-cols-5 gap-4">
          {users.map((user) => {
            const userStatus = getUserStatus(user);

            return (
              <Card 
                key={user.id} 
                className="shadow-sm border border-divider hover:shadow-md transition-shadow duration-200"
              >
                <CardHeader className="pb-2">
                  <div className="flex justify-between items-start w-full">
                    <div className="flex-1 min-w-0">
                      <h3 className="font-semibold text-foreground truncate text-sm">
                        {user.name || user.user}
                      </h3>
                      <p className="text-xs text-default-500 truncate">@{user.user}</p>
                    </div>
                    <div className="flex items-center gap-1.5 ml-2">
                      <Chip 
                        color={userStatus.color} 
                        variant="flat" 
                        size="sm"
                        className="text-xs"
                      >
                        {userStatus.text}
                      </Chip>
                    </div>
                  </div>
                </CardHeader>

                <CardBody className="pt-0 pb-3">

                  <div className="flex flex-wrap gap-1.5 pt-2">

                      <Button
                        size="sm"
                        variant="flat"
                        color="primary"
                        onPress={() => handleEdit(user)}
                        className="flex-1 min-h-8"
                        startContent={<EditIcon className="w-3 h-3" />}
                      >
                        编辑
                      </Button>

                      <Button
                        size="sm"
                        variant="flat"
                        color="success"
                        onPress={() => handleManageTunnels(user)}
                        className="flex-1 min-h-8"
                        startContent={<SettingsIcon className="w-3 h-3" />}
                      >
                        权限
                      </Button>
                      <Button
                        size="sm"
                        variant="flat"
                        color="danger"
                        onPress={() => handleDelete(user)}
                        className="flex-1 min-h-8"
                        startContent={<DeleteIcon className="w-3 h-3" />}
                      >
                        删除
                      </Button>
                    </div>

                </CardBody>
              </Card>
            );
          })}
        </div>
      )}

      {pagination.total > pagination.size && (
        <div className="mt-6 flex justify-center">
          <Pagination
            page={pagination.current}
            total={Math.max(1, Math.ceil(pagination.total / pagination.size))}
            onChange={(current) => setPagination(previous => ({ ...previous, current }))}
            showControls
            isDisabled={loading}
          />
        </div>
      )}

      {/* 用户表单模态框 */}
      <Modal
        isOpen={isUserModalOpen}
        onClose={closeUserModal}
        size="2xl"
      scrollBehavior="outside"
      backdrop="blur"
      placement="center"
      >
        <ModalContent>
          <ModalHeader>
            {isEdit ? '编辑用户' : '新增用户'}
          </ModalHeader>
          <ModalBody>
            <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
              <Input
                label="用户名"
                value={userForm.user}
                onChange={(e) => setUserForm(prev => ({ ...prev, user: e.target.value }))}
                isRequired
              />
              <div className="user-password-field">
                <Input
                  label="密码"
                  type={passwordVisible ? 'text' : 'password'}
                  value={userForm.pwd}
                  onChange={(e) => setUserForm(prev => ({ ...prev, pwd: e.target.value }))}
                  placeholder={isEdit ? '留空则不修改密码' : '自动生成或手动输入密码'}
                  isRequired={!isEdit}
                  autoComplete="new-password"
                  endContent={<button type="button" className="user-password-visibility" onClick={() => setPasswordVisible(value => !value)} aria-label={passwordVisible ? '隐藏密码' : '显示密码'} aria-pressed={passwordVisible}><ConsoleIcon name={passwordVisible ? 'eye-off' : 'eye'}/></button>}
                />
                <div className="user-password-tools">
                  {!isEdit && <Button size="sm" variant="flat" color="primary" startContent={<ConsoleIcon name="refresh" size={14}/>} onPress={() => { const password = newPassword(); if (password) setUserForm(previous => ({ ...previous, pwd: password })); }}>重新生成</Button>}
                  <Button size="sm" variant="bordered" isDisabled={!userForm.pwd} startContent={<ConsoleIcon name="copy" size={14}/>} onPress={copyUserPassword}>复制密码</Button>
                </div>
                <p className="user-password-hint">{isEdit ? '留空则保留原密码' : '自动生成 20 位密码，含大小写字母、数字和符号，可手动修改。'}</p>
              </div>

            </div>

            <RadioGroup
              label="状态"
              value={userForm.status.toString()}
              onValueChange={(value: string) => setUserForm(prev => ({ ...prev, status: Number(value) }))}
              orientation="horizontal"
            >
              <Radio value="1">正常</Radio>
              <Radio value="0">禁用</Radio>
            </RadioGroup>
            <p className="text-small text-default-500">禁用账号会暂停该用户的全部转发；离线节点会在恢复连接后同步暂停。重新启用账号不会自动恢复转发。</p>
          </ModalBody>
          <ModalFooter>
            <Button onPress={closeUserModal}>
              取消
            </Button>
            <Button
              color="primary"
              onPress={handleSubmitUser}
              isLoading={userFormLoading}
            >
              确定
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 隧道权限管理模态框 */}
      <Modal
        isOpen={isTunnelModalOpen}
        onClose={onTunnelModalClose}
        size="2xl"
      scrollBehavior="outside"
      backdrop="blur"
      placement="center"
        isDismissable={false}
        classNames={{
          base: "max-w-[95vw] sm:max-w-4xl"
        }}
      >
        <ModalContent>
          <ModalHeader>
            用户 {currentUser?.user} 的隧道权限管理
          </ModalHeader>
          <ModalBody>
            <div className="space-y-6">
              {/* 分配新权限部分 */}
              <div>
                <h3 className="text-lg font-semibold mb-4">分配新权限</h3>
                <div className="space-y-4">

                  <label className="grid gap-1.5 text-sm">
                    <span>选择隧道</span>
                    <select className="min-h-10 w-full rounded-lg border border-divider bg-background px-3 text-sm text-foreground"
                      value={tunnelForm.tunnelId ?? ''} onChange={event => {
                        const tunnelId = Number(event.target.value) || null;
                        setTunnelForm({ tunnelId, entryAddressMode: 'NONE', entryDomainId: null });
                        setAssignEntryDomains([]);
                        if (tunnelId) loadAssignEntryDomains(tunnelId);
                      }}>
                      <option value="">{availableTunnels.length ? '请选择' : '暂无可分配隧道'}</option>
                      {availableTunnels.map(tunnel => (
                        <option key={tunnel.id} value={tunnel.id}>{tunnel.name}</option>
                      ))}
                    </select>
                  </label>

                  <div className="rounded-lg border border-divider bg-default-50/60 p-3 space-y-3">
                    <div>
                      <p className="text-sm font-medium">用户可见入口地址</p>
                      <p className="text-xs text-default-500 mt-1">
                        仅影响该用户在转发页看到、复制的入口地址；不会修改 DDNS、节点或转发规则。
                      </p>
                    </div>
                    <RadioGroup
                      value={tunnelForm.entryAddressMode}
                      onValueChange={(value) => setTunnelForm(prev => ({
                        ...prev,
                        entryAddressMode: value as UserTunnelForm['entryAddressMode'],
                        entryDomainId: value === 'CUSTOM' ? prev.entryDomainId : null
                      }))}
                      isDisabled={!tunnelForm.tunnelId || assignEntryDomainsLoading}
                      classNames={{ wrapper: 'gap-2' }}
                    >
                      <Radio value="NONE">不分配解析域名（显示原始入口）</Radio>
                      <Radio value="DEFAULT" isDisabled={!assignEntryDomains.some(domain => domain.defaultDomain)}>
                        使用默认解析域名{assignEntryDomains.find(domain => domain.defaultDomain)?.domain
                          ? `：${assignEntryDomains.find(domain => domain.defaultDomain)?.domain}`
                          : ''}
                      </Radio>
                      <Radio value="CUSTOM" isDisabled={assignEntryDomains.length === 0}>指定解析域名</Radio>
                    </RadioGroup>
                    {tunnelForm.entryAddressMode === 'CUSTOM' && (
                      <label className="grid gap-1.5 text-sm">
                        <span>为该用户指定解析域名</span>
                        <select className="min-h-10 w-full rounded-lg border border-divider bg-background px-3 text-sm text-foreground"
                          value={tunnelForm.entryDomainId ?? ''} disabled={assignEntryDomainsLoading || assignEntryDomains.length === 0}
                          onChange={event => {
                            const entryDomainId = Number(event.target.value) || null;
                            setTunnelForm(prev => ({ ...prev, entryDomainId }));
                          }}>
                          <option value="">请选择解析域名</option>
                          {assignEntryDomains.map(domain => (
                            <option key={domain.id} value={domain.id}>
                              {domain.domain}{domain.defaultDomain ? '（默认）' : ''}
                            </option>
                          ))}
                        </select>
                      </label>
                    )}
                    {tunnelForm.tunnelId && !assignEntryDomainsLoading && assignEntryDomains.length === 0 && (
                      <p className="text-xs text-warning">该隧道还没有解析域名；目前只能给用户显示原始入口。</p>
                    )}
                  </div>

                  <Button
                    color="primary"
                    onPress={handleAssignTunnel}
                    isLoading={assignLoading}
                  >
                    分配权限
                  </Button>
                </div>
              </div>

              {/* 已有权限部分 */}
              <div>
                <h3 className="text-lg font-semibold mb-4">已有权限</h3>
                <Table
                  aria-label="用户隧道权限列表"
                  classNames={{
                    wrapper: "shadow-none",
                    th: "bg-gray-50 dark:bg-gray-800 text-gray-700 dark:text-gray-300 font-medium"
                  }}
                >
                  <TableHeader>
                    <TableColumn>隧道名称</TableColumn>
                    <TableColumn>用户入口</TableColumn>

                    <TableColumn>状态</TableColumn>

                    <TableColumn>操作</TableColumn>
                  </TableHeader>
                  <TableBody
                    items={userTunnels}
                    isLoading={tunnelListLoading}
                    loadingContent={<Spinner />}
                    emptyContent="暂无隧道权限"
                  >
                    {(userTunnel) => (
                      <TableRow key={userTunnel.id}>
                        <TableCell>{userTunnel.tunnelName}</TableCell>
                        <TableCell>
                          <Chip
                            size="sm"
                            variant="flat"
                            color={userTunnel.entryAddressMode === 'NONE' || !userTunnel.entryAddressMode ? 'default' : 'primary'}
                          >
                            {getEntryAddressLabel(userTunnel)}
                          </Chip>
                        </TableCell>
                        <TableCell>
                          <Chip
                            color={userTunnel.status === 1 ? 'success' : 'danger'}
                            size="sm"
                            variant="flat"
                          >
                            {userTunnel.status === 1 ? '正常' : '禁用'}
                          </Chip>
                        </TableCell>

                        <TableCell>
                          <div className="flex items-center gap-2">
                            <Button
                              size="sm"
                              variant="flat"
                              color="primary"
                              isIconOnly
                              onClick={() => handleEditTunnel(userTunnel)}
                            >
                              <EditIcon className="w-4 h-4" />
                            </Button>

                            <Button
                              size="sm"
                              variant="flat"
                              color="danger"
                              isIconOnly
                              onClick={() => handleRemoveTunnel(userTunnel)}
                            >
                              <DeleteIcon className="w-4 h-4" />
                            </Button>
                          </div>
                        </TableCell>
                      </TableRow>
                    )}
                  </TableBody>
                </Table>
              </div>
            </div>
          </ModalBody>
          <ModalFooter>
            <Button onPress={onTunnelModalClose}>
              关闭
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 编辑隧道权限模态框 */}
      <Modal
        isOpen={isEditTunnelModalOpen}
        onClose={onEditTunnelModalClose}
        size="2xl"
      scrollBehavior="outside"
      backdrop="blur"
      placement="center"
        isDismissable={false}
      >
        <ModalContent>
          <ModalHeader>
            编辑隧道权限 - {editTunnelForm?.tunnelName}
          </ModalHeader>
          <ModalBody>
            {editTunnelForm && (
              <>

                <div className="rounded-lg border border-divider bg-default-50/60 p-3 space-y-3 mt-4">
                  <div>
                    <p className="text-sm font-medium">用户可见入口地址</p>
                    <p className="text-xs text-default-500 mt-1">
                      修改后，用户只会在自己的转发页看到所选地址；现有转发规则与 DDNS 不变。
                    </p>
                  </div>
                  <RadioGroup
                    value={editTunnelForm.entryAddressMode || 'NONE'}
                    onValueChange={(value) => setEditTunnelForm(prev => prev ? ({
                      ...prev,
                      entryAddressMode: value as UserTunnelForm['entryAddressMode'],
                      entryDomainId: value === 'CUSTOM' ? prev.entryDomainId ?? null : null
                    }) : null)}
                    isDisabled={editEntryDomainsLoading}
                    classNames={{ wrapper: 'gap-2' }}
                  >
                    <Radio value="NONE">不分配解析域名（显示原始入口）</Radio>
                    <Radio value="DEFAULT" isDisabled={!editEntryDomains.some(domain => domain.defaultDomain)}>
                      使用默认解析域名{editEntryDomains.find(domain => domain.defaultDomain)?.domain
                        ? `：${editEntryDomains.find(domain => domain.defaultDomain)?.domain}`
                        : ''}
                    </Radio>
                    <Radio value="CUSTOM" isDisabled={editEntryDomains.length === 0}>指定解析域名</Radio>
                  </RadioGroup>
                  {(editTunnelForm.entryAddressMode || 'NONE') === 'CUSTOM' && (
                    <label className="grid gap-1.5 text-sm">
                      <span>为该用户指定解析域名</span>
                      <select className="min-h-10 w-full rounded-lg border border-divider bg-background px-3 text-sm text-foreground"
                        value={editTunnelForm.entryDomainId ?? ''} disabled={editEntryDomainsLoading || editEntryDomains.length === 0}
                        onChange={event => {
                          const entryDomainId = Number(event.target.value) || null;
                          setEditTunnelForm(prev => prev ? { ...prev, entryDomainId } : null);
                        }}>
                        <option value="">请选择解析域名</option>
                        {editEntryDomains.map(domain => (
                          <option key={domain.id} value={domain.id}>
                            {domain.domain}{domain.defaultDomain ? '（默认）' : ''}
                          </option>
                        ))}
                      </select>
                    </label>
                  )}
                  {!editEntryDomainsLoading && editEntryDomains.length === 0 && (
                    <p className="text-xs text-warning">该隧道没有解析域名；可保留或改为原始入口。</p>
                  )}
                </div>

                <RadioGroup
                  label="状态"
                  value={editTunnelForm.status.toString()}
                  onValueChange={(value: string) => setEditTunnelForm(prev => prev ? { ...prev, status: Number(value) } : null)}
                  orientation="horizontal"
                >
                  <Radio value="1">正常</Radio>
                  <Radio value="0">禁用</Radio>
                </RadioGroup>
              </>
            )}
          </ModalBody>
          <ModalFooter>
            <Button onPress={onEditTunnelModalClose}>
              取消
            </Button>
            <Button
              color="primary"
              onPress={handleUpdateTunnel}
              isLoading={editTunnelLoading}
            >
              确定
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 删除确认对话框 */}
      <Modal
        isOpen={isDeleteModalOpen}
        onClose={onDeleteModalClose}
        size="2xl"
      scrollBehavior="outside"
      backdrop="blur"
      placement="center"
      >
        <ModalContent>
          <ModalHeader className="flex flex-col gap-1">
            确认删除用户
          </ModalHeader>
          <ModalBody>
            <div className="flex items-center gap-4">
              <div className="w-12 h-12 bg-danger-100 rounded-full flex items-center justify-center">
                <DeleteIcon className="w-6 h-6 text-danger" />
              </div>
              <div className="flex-1">
                <p className="text-foreground">
                  确定要删除用户 <span className="font-semibold text-danger">"{userToDelete?.user}"</span> 吗？
                </p>
                <p className="text-small text-default-500 mt-1">
                  账号、隧道授权和所属转发将一并删除，节点配置会自动清理。此操作不可撤销。
                </p>
              </div>
            </div>
          </ModalBody>
          <ModalFooter>
            <Button 
              variant="light" 
              onPress={onDeleteModalClose}
            >
              取消
            </Button>
            <Button 
              color="danger" 
              onPress={handleConfirmDelete}
              isLoading={deletingUser}
            >
              确认删除
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      {/* 删除隧道权限确认对话框 */}
      <Modal
        isOpen={isDeleteTunnelModalOpen}
        onClose={onDeleteTunnelModalClose}
        size="2xl"
      scrollBehavior="outside"
      backdrop="blur"
      placement="center"
      >
        <ModalContent>
          <ModalHeader className="flex flex-col gap-1">
            确认删除隧道权限
          </ModalHeader>
          <ModalBody>
            <div className="flex items-center gap-4">
              <div className="w-12 h-12 bg-danger-100 rounded-full flex items-center justify-center">
                <DeleteIcon className="w-6 h-6 text-danger" />
              </div>
              <div className="flex-1">
                <p className="text-foreground">
                  确定要删除用户 <span className="font-semibold">{currentUser?.user}</span> 对隧道 <span className="font-semibold text-danger">"{tunnelToDelete?.tunnelName}"</span> 的权限吗？
                </p>
                <p className="text-small text-default-500 mt-1">
                  删除后该用户将无法使用此隧道创建转发，此操作不可撤销。
                </p>
              </div>
            </div>
          </ModalBody>
          <ModalFooter>
            <Button 
              variant="light" 
              onPress={onDeleteTunnelModalClose}
            >
              取消
            </Button>
            <Button 
              color="danger" 
              onPress={handleConfirmRemoveTunnel}
            >
              确认删除
            </Button>
          </ModalFooter>
        </ModalContent>
      </Modal>

      </div>

  );
}
