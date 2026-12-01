package com.admin.common.task;

import com.admin.common.constants.ForwardStatus;
import com.admin.common.dto.ForwardSyncSummary;
import com.admin.common.dto.GostDto;
import com.admin.common.lang.R;
import com.admin.common.service.ForwardPortReservationService;
import com.admin.common.utils.GostUtil;
import com.admin.common.utils.TunnelIngressNodeResolver;
import com.admin.common.utils.WebSocketServer;
import com.admin.entity.Forward;
import com.admin.entity.ForwardSyncTask;
import com.admin.entity.Tunnel;
import com.admin.entity.User;
import com.admin.entity.UserTunnel;
import com.admin.mapper.ForwardSyncTaskMapper;
import com.admin.mapper.NodeMapper;
import com.admin.service.ForwardService;
import com.admin.service.TunnelService;
import com.admin.service.UserService;
import com.admin.service.UserTunnelService;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationAdapter;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import jakarta.annotation.Resource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Persists one command per ingress/egress endpoint before a GOST command is
 * sent.  A forwarding record therefore never disappears, or claims to be
 * safely paused/resumed, while a subset of its nodes still disagrees.
 */
@Slf4j
@Service
public class ForwardSyncTaskService {
    @Resource private com.admin.common.service.UserProtocolPolicyService userProtocolPolicyService;
    @Resource
    private com.admin.common.service.UserTunnelAliasService userTunnelAliasService;

    private static final String ENDPOINT_INGRESS = "ingress";
    private static final String ENDPOINT_EGRESS = "egress";
    private static final String OPERATION_PAUSE = "pause";
    private static final String OPERATION_RESUME = "resume";
    private static final String OPERATION_DELETE = "delete";
    private static final String OPERATION_CLEANUP = "cleanup";
    private static final String OPERATION_POOL_CLEANUP = "pool_cleanup";
    public static final String OPERATION_RETARGET = "retarget";
    private static final long WAIT_FOR_CONNECTION = Long.MAX_VALUE;
    private final Object[] endpointLocks = new Object[512];

    public ForwardSyncTaskService() {
        Arrays.setAll(endpointLocks, index -> new Object());
    }
    private static final String TASK_PENDING = "pending";
    private static final String TASK_RUNNING = "running";
    private static final String TASK_SUCCEEDED = "succeeded";

    private static final int TUNNEL_TYPE_TUNNEL_FORWARD = 2;
    private static final int RETRY_BATCH_SIZE = 128;
    private static final long STALE_RUNNING_MILLIS = 2 * 60 * 1000L;
    private static final long DELETE_SETTLE_MILLIS = 30 * 1000L;
    private static final long PAUSE_FLOW_GRACE_MILLIS = 30 * 1000L;
    private static final long COMPLETED_TASK_RETENTION_MILLIS = 7L * 24 * 60 * 60 * 1000L;

    @Resource
    private ForwardSyncTaskMapper forwardSyncTaskMapper;

    @Resource
    private NodeMapper nodeMapper;

    @Resource
    private com.admin.mapper.UserMapper userMapper;

    @Resource
    @Lazy
    private ForwardService forwardService;

    @Resource
    private TunnelService tunnelService;

    @Resource
    private UserService userService;

    @Resource
    private UserTunnelService userTunnelService;

    @Resource
    private TunnelIngressNodeResolver ingressNodeResolver;

    @Resource
    @Lazy
    private ForwardSyncTaskExecutor forwardSyncTaskExecutor;

    @Resource
    private ForwardPortReservationService forwardPortReservationService;

    /** Proxy reference used when a completion must start a new transaction. */
    @Resource
    @Lazy
    private ForwardSyncTaskService self;

    public R requestPause(Long forwardId) {
        return self.beginOperation(forwardId, OPERATION_PAUSE, false);
    }

    public R requestResume(Long forwardId) {
        return self.beginOperation(forwardId, OPERATION_RESUME, false);
    }

    public R requestDelete(Long forwardId) {
        return self.beginOperation(forwardId, OPERATION_DELETE, false);
    }

    /** Account disable and all pause intents commit together, including in-flight resumes. */
    @Transactional
    public void pauseAllForUser(Long userId) {
        List<Forward> forwards = forwardService.list(new QueryWrapper<Forward>().eq("user_id", userId)
                .in("status", ForwardStatus.ACTIVE, ForwardStatus.SYNCING, ForwardStatus.ERROR));
        for (Forward forward : forwards) {
            R result = self.queueSafetyPause(forward.getId());
            if (result.getCode() != 0) throw new IllegalStateException("暂停用户转发失败：" + result.getMsg());
        }
    }

    /** Durable cleanup snapshots survive the immediate removal of a node's tunnels/forwards. */
    @Transactional
    public void prepareCascadeDelete(Forward forward, Tunnel tunnel) {
        long now = System.currentTimeMillis();
        Set<String> names = new LinkedHashSet<>(userTunnelAliasService.legacyNames(forward, findUserTunnel(forward)));
        names.add(serviceName(forward));
        List<ForwardSyncTask> previous = forwardSyncTaskMapper.selectList(
                new QueryWrapper<ForwardSyncTask>().eq("forward_id", forward.getId()));
        for (ForwardSyncTask task : previous) {
            if (task.getServiceName() != null) names.add(task.getServiceName());
        }
        forwardSyncTaskMapper.cancelOperationsForForward(forward.getId(), now);
        Set<CleanupEndpoint> endpoints = new LinkedHashSet<>();
        if (tunnel != null) {
            for (Long nodeId : ingressNodeResolver.resolveNodeIds(tunnel)) {
                endpoints.add(new CleanupEndpoint(nodeId, ENDPOINT_INGRESS));
            }
            if (tunnel.getInNodeId() != null) endpoints.add(new CleanupEndpoint(tunnel.getInNodeId(), ENDPOINT_INGRESS));
            if (Objects.equals(tunnel.getType(), TUNNEL_TYPE_TUNNEL_FORWARD) && tunnel.getOutNodeId() != null) {
                endpoints.add(new CleanupEndpoint(tunnel.getOutNodeId(), ENDPOINT_EGRESS));
            }
        }
        for (var reservation : forwardPortReservationService.claimsForForward(forward.getId())) {
            endpoints.add(new CleanupEndpoint(reservation.getNodeId(), reservation.getEndpoint()));
        }
        // A previous operation can still own a listener on a removed endpoint.
        for (ForwardSyncTask task : previous) {
            if (task.getNodeId() != null && task.getEndpoint() != null) {
                endpoints.add(new CleanupEndpoint(task.getNodeId(), task.getEndpoint()));
            }
        }
        for (CleanupEndpoint endpoint : endpoints) {
            for (String name : names) queueCleanup(forward, endpoint.nodeId(), endpoint.role(), name, now);
        }
    }

    private record CleanupEndpoint(Long nodeId, String role) { }

    public void releaseUnneededCascadeReservations(Long forwardId) {
        if (pendingCleanup(forwardId) == 0) forwardPortReservationService.releaseAll(forwardId);
    }

    private void queueCleanup(Forward forward, Long nodeId, String endpoint, String name, long now) {
        String operationId = UUID.randomUUID().toString();
        ForwardSyncTask task = newTask(operationId, forward, nodeId, endpoint,
                OPERATION_CLEANUP, name, ForwardStatus.DELETING, now);
        if (forwardSyncTaskMapper.insert(task) != 1) throw new IllegalStateException("保存节点清理任务失败");
        runAfterCommit(() -> {
            try { forwardSyncTaskExecutor.dispatchOperation(operationId); }
            catch (RuntimeException e) { log.warn("节点清理任务等待定时重试: {}", operationId); }
        });
    }

    /** Called only after the pool has confirmed DNS withdrawal and detached this single ingress. */
    @Transactional
    public void preparePoolIngressCleanup(Forward forward,Long nodeId,Set<String> observedNames) {
        long now=System.currentTimeMillis();
        var names=new LinkedHashSet<>(observedNames);
        names.addAll(userTunnelAliasService.legacyNames(forward,findUserTunnel(forward)));
        names.add(serviceName(forward));
        String operation=UUID.randomUUID().toString();
        for(String name:names) {
            var task=newTask(operation,forward,nodeId,ENDPOINT_INGRESS,OPERATION_POOL_CLEANUP,name,ForwardStatus.DELETING,now);
            if(forwardSyncTaskMapper.insert(task)!=1) throw new IllegalStateException("流量池入口清理任务保存失败");
        }
        runAfterCommit(()-> {
            try { forwardSyncTaskExecutor.dispatchOperation(operation); }
            catch(RuntimeException busy) { log.warn("流量池入口清理等待定时重试: {}",operation); }
        });
    }

    private void executePoolIngressCleanup(ForwardSyncTask task,long now) {
        Forward forward=forwardService.getById(task.getForwardId());
        Tunnel tunnel=forward==null?null:tunnelService.getById(forward.getTunnelId());
        if(tunnel!=null && ingressNodeResolver.isIngressNode(tunnel,task.getNodeId())) {
            forwardSyncTaskMapper.markCancelled(task.getId(),now);
            return;
        }
        String failure=deleteIngress(task.getNodeId(),task.getServiceName(),false);
        if(failure!=null && nodeMapper.selectById(task.getNodeId())!=null) {
            forwardSyncTaskMapper.markRetry(task.getId(),failure,nextRetryTime(task,now),now);
            return;
        }
        if(forwardSyncTaskMapper.markSucceeded(task.getId(),now)==1) {
            if(forwardSyncTaskMapper.selectByOperationId(task.getOperationId()).stream()
                    .allMatch(item->TASK_SUCCEEDED.equals(item.getTaskStatus()))) {
                forwardPortReservationService.releaseIngress(task.getForwardId(),task.getNodeId());
                forwardSyncTaskMapper.deleteByOperationId(task.getOperationId());
            }
        }
    }

    /** A cancelled resume can arrive after deletion; persist another cleanup for its late ACK. */
    @Transactional
    public void queueLateCleanup(ForwardSyncTask previous) {
        Forward snapshot = new Forward();
        snapshot.setId(previous.getForwardId());
        queueCleanup(snapshot, previous.getNodeId(), previous.getEndpoint(), previous.getServiceName(),
                System.currentTimeMillis());
    }

    private void executeCleanup(ForwardSyncTask task, long now) {
        String failure = ENDPOINT_EGRESS.equals(task.getEndpoint())
                ? deleteEgress(task.getNodeId(), task.getServiceName())
                : deleteIngress(task.getNodeId(), task.getServiceName(), true);
        // A retired node cannot authenticate again. Existing nodes must ACK even if offline now.
        if (failure == null || nodeMapper.selectById(task.getNodeId()) == null) {
            forwardSyncTaskMapper.markSucceeded(task.getId(), now);
            self.releaseCleanupReservations(task.getForwardId());
            closeRetiredNodeIfClean(task.getNodeId());
        } else {
            forwardSyncTaskMapper.markRetry(task.getId(), failure,
                    nextRetryTime(task, now), now);
        }
    }

    @Transactional
    public void releaseCleanupReservations(Long forwardId) {
        if (forwardService.getById(forwardId) != null) return;
        releaseUnneededCascadeReservations(forwardId);
    }

    private long pendingCleanup(Long forwardId) {
        return forwardSyncTaskMapper.selectCount(new QueryWrapper<ForwardSyncTask>()
                .eq("forward_id", forwardId).eq("operation", OPERATION_CLEANUP)
                .in("task_status", TASK_PENDING, TASK_RUNNING));
    }

    public void closeRetiredNodeIfClean(Long nodeId) {
        if (nodeMapper.selectById(nodeId) != null) return;
        long pending = forwardSyncTaskMapper.selectCount(new QueryWrapper<ForwardSyncTask>()
                .eq("node_id", nodeId).eq("operation", OPERATION_CLEANUP)
                .in("task_status", TASK_PENDING, TASK_RUNNING));
        if (pending == 0) com.admin.common.utils.WebSocketServer.closeNodeSession(nodeId);
    }

    public boolean hasPendingRetarget(Long forwardId) {
        return forwardSyncTaskMapper.countPendingRetarget(forwardId) != 0;
    }

    /** The caller holds the owner and forward locks used by the normal edit path. */
    @Transactional(propagation = Propagation.MANDATORY)
    public R retarget(Forward forward, String destination, Set<Long> ingressIds, String serviceName) {
        long now = System.currentTimeMillis();
        if (!forwardService.update(null, new UpdateWrapper<Forward>().eq("id", forward.getId())
                .set("remote_addr", destination).set("status", ForwardStatus.ACTIVE).set("updated_time", now))) {
            return R.err("保存转发目标失败");
        }
        forwardSyncTaskMapper.deleteRetargetForForward(forward.getId());
        String operationId = UUID.randomUUID().toString();
        for (Long nodeId : ingressIds) {
            ForwardSyncTask task = newTask(operationId, forward, nodeId, ENDPOINT_INGRESS,
                    OPERATION_RETARGET, serviceName, ForwardStatus.ACTIVE, now);
            if (WebSocketServer.nodeConnectionIdentity(nodeId) == null) task.setNextRetryTime(WAIT_FOR_CONNECTION);
            if (forwardSyncTaskMapper.insert(task) != 1) throw new IllegalStateException("保存入口同步任务失败");
        }
        dispatchAfterCommit(operationId);
        return queued("目标已保存，在线入口正在同步，离线入口将在重新连接后补发", operationId, ingressIds.size());
    }

    /**
     * Entitlement enforcement may supersede a half-finished manual resume.
     * It never marks the forward paused until every endpoint has acknowledged
     * the compensating pause command.
     */
    public R queueSafetyPause(Long forwardId) {
        return self.beginOperation(forwardId, OPERATION_PAUSE, true);
    }

    @Transactional
    public R beginOperation(Long forwardId, String operation, boolean supersede) {
        if (forwardId == null) {
            return R.err("转发不存在");
        }
        Forward forward = forwardService.getById(forwardId);
        if (forward == null) {
            return R.err("转发不存在");
        }
        if (OPERATION_RESUME.equals(operation)) {
            // Serialize with account disable before accepting a new resume intent.
            User owner = userMapper.lockById(forward.getUserId().longValue());
            if (owner == null || !Objects.equals(owner.getStatus(), 1)) return R.err("转发所属用户已禁用");
        }
        forward = forwardService.getOne(new QueryWrapper<Forward>().eq("id", forwardId).last("FOR UPDATE"));
        if (forward == null) return R.err("转发不存在");
        if (Objects.equals(forward.getStatus(), ForwardStatus.DELETING)) {
            return OPERATION_DELETE.equals(operation)
                    ? queued("删除同步仍在进行中", null, 0)
                    : R.err("转发正在删除同步中，暂不能修改状态");
        }
        if (Objects.equals(forward.getStatus(), ForwardStatus.SYNCING)) {
            if (!supersede) {
                return R.err("转发正在与节点同步，请等待当前操作完成");
            }
            // Cancel completed rows as well: an in-flight resume must not
            // finalise to ACTIVE after the safety pause has been requested.
            forwardSyncTaskMapper.cancelOperationsForForward(forwardId, System.currentTimeMillis());
        }

        Tunnel tunnel = tunnelService.getById(forward.getTunnelId());
        if (tunnel == null) {
            return R.err("隧道不存在，无法同步节点配置");
        }
        if (OPERATION_RESUME.equals(operation)) {
            String denied = resumeDeniedReason(forward, tunnel);
            if (denied != null) {
                return R.err(denied);
            }
        }

        Set<Long> ingressNodeIds = new LinkedHashSet<>(ingressNodeResolver.resolveNodeIds(tunnel));
        if (ingressNodeIds.isEmpty()) {
            return R.err("隧道没有可同步的入口节点");
        }
        if (Objects.equals(tunnel.getType(), TUNNEL_TYPE_TUNNEL_FORWARD) && tunnel.getOutNodeId() == null) {
            return R.err("隧道没有可同步的出口节点");
        }

        String serviceName = serviceName(forward);
        String operationId = UUID.randomUUID().toString();
        int targetStatus = OPERATION_PAUSE.equals(operation) ? ForwardStatus.PAUSED : ForwardStatus.ACTIVE;
        int transientStatus = OPERATION_DELETE.equals(operation) ? ForwardStatus.DELETING : ForwardStatus.SYNCING;
        long now = System.currentTimeMillis();

        UpdateWrapper<Forward> update = new UpdateWrapper<>();
        update.eq("id", forwardId)
                .eq("status", forward.getStatus())
                .set("status", transientStatus)
                .set("updated_time", now);
        if (OPERATION_RESUME.equals(operation)) {
            update.set("flow_grace_until", null);
        }
        if (!forwardService.update(null, update)) {
            return R.err("更新转发同步状态失败");
        }

        forwardSyncTaskMapper.deleteRetargetForForward(forwardId);
        List<ForwardSyncTask> tasks = new ArrayList<>();
        for (Long nodeId : ingressNodeIds) {
            tasks.add(newTask(operationId, forward, nodeId, ENDPOINT_INGRESS, operation,
                    serviceName, targetStatus, now));
        }
        if (Objects.equals(tunnel.getType(), TUNNEL_TYPE_TUNNEL_FORWARD)) {
            tasks.add(newTask(operationId, forward, tunnel.getOutNodeId(), ENDPOINT_EGRESS, operation,
                    serviceName, targetStatus, now));
        }
        for (ForwardSyncTask task : tasks) {
            if (forwardSyncTaskMapper.insert(task) != 1) {
                throw new IllegalStateException("保存节点同步任务失败");
            }
        }

        dispatchAfterCommit(operationId);
        String message = OPERATION_DELETE.equals(operation)
                ? "已进入删除同步队列，等待所有节点确认清理"
                : "已进入节点同步队列";
        return queued(message, operationId, tasks.size());
    }

    private void dispatchAfterCommit(String operationId) {
        // Claim on a worker, outside the committing transaction.
        runAfterCommit(() -> {
            try {
                forwardSyncTaskExecutor.dispatchOperation(operationId);
            } catch (RuntimeException exception) {
                log.warn("节点同步调度器繁忙，操作 {} 将由定时任务重试", operationId);
            }
        });
    }

    /** Called only by the bounded executor after a database claim. */
    public void executeClaimedTask(Long taskId) {
        if (taskId == null) {
            return;
        }
        ForwardSyncTask task = forwardSyncTaskMapper.selectById(taskId);
        if (task == null || !TASK_RUNNING.equals(task.getTaskStatus())) {
            return;
        }
        int stripe = Math.floorMod(Objects.hash(task.getForwardId(), task.getNodeId()), endpointLocks.length);
        synchronized (endpointLocks[stripe]) {
            // A newer target or a deletion can supersede the task while it waits.
            ForwardSyncTask current = forwardSyncTaskMapper.selectById(taskId);
            if (current != null && TASK_RUNNING.equals(current.getTaskStatus())) executeCurrentTask(current);
        }
    }

    private void executeCurrentTask(ForwardSyncTask task) {
        Long taskId = task.getId();
        long now = System.currentTimeMillis();
        try {
            if (OPERATION_RETARGET.equals(task.getOperation())) {
                executeRetarget(task, now);
                return;
            }
            if (OPERATION_CLEANUP.equals(task.getOperation())) {
                executeCleanup(task, now);
                return;
            }
            if (OPERATION_POOL_CLEANUP.equals(task.getOperation())) {
                executePoolIngressCleanup(task,now);
                return;
            }
            Forward forward = forwardService.getById(task.getForwardId());
            if (forward == null) {
                forwardSyncTaskMapper.markSucceeded(task.getId(), now);
                return;
            }
            if (!isStillDesired(task, forward)) {
                forwardSyncTaskMapper.markCancelled(task.getId(), now);
                return;
            }

            if (OPERATION_RESUME.equals(task.getOperation())) {
                Tunnel currentTunnel = tunnelService.getById(forward.getTunnelId());
                if(currentTunnel!=null && ENDPOINT_INGRESS.equals(task.getEndpoint())
                        && !ingressNodeResolver.isIngressNode(currentTunnel,task.getNodeId())) {
                    forwardSyncTaskMapper.markCancelled(taskId,now);
                    return;
                }
                String denied = currentTunnel == null ? "隧道不存在" : resumeDeniedReason(forward, currentTunnel);
                if (denied != null) {
                    self.queueSafetyPause(forward.getId());
                    return;
                }
            }

            String failure = executeEndpoint(task, forward);
            if (failure == null) {
                if (forwardSyncTaskMapper.markSucceeded(task.getId(), now) == 1) {
                    finalizeIfComplete(task.getOperationId());
                } else {
                    compensateCancelledCommand(task, forward);
                }
                return;
            }
            forwardSyncTaskMapper.markRetry(task.getId(), failure, nextRetryTime(task, now, failure), now);
        } catch (Exception exception) {
            String error = safeMessage(exception.getMessage(), exception.getClass().getSimpleName());
            log.warn("转发节点同步任务 {} 失败: {}", taskId, error);
            forwardSyncTaskMapper.markRetry(taskId, error, nextRetryTime(task, now, error), now);
        }
    }

    /** Retry ready tasks promptly when a node sends a new inventory report. */
    public void retryPendingForNode(Long nodeId) {
        if (nodeId == null) return;
        long now = System.currentTimeMillis();
        forwardSyncTaskMapper.makeReadyForNode(nodeId, now);
        dispatch(forwardSyncTaskMapper.selectReadyForNode(nodeId, now, RETRY_BATCH_SIZE));
    }

    @Scheduled(fixedDelay = 15_000L)
    public void retryPending() {
        long now = System.currentTimeMillis();
        forwardSyncTaskMapper.requeueStaleRunning(now - STALE_RUNNING_MILLIS, now);
        dispatch(forwardSyncTaskMapper.selectReady(now, RETRY_BATCH_SIZE));
    }

    /** Keep the record briefly after all delete ACKs for sequenced tail flow. */
    @Scheduled(fixedDelay = 10_000L)
    public void finalizeCompletedDeletes() {
        List<String> operationIds = forwardSyncTaskMapper.selectCompletedDeleteOperationIds(
                System.currentTimeMillis() - DELETE_SETTLE_MILLIS, RETRY_BATCH_SIZE);
        for (String operationId : operationIds) {
            self.finalizeDelete(operationId);
        }
    }

    @Scheduled(cron = "0 45 3 * * ?")
    public void purgeCompletedTasks() {
        long cutoff = System.currentTimeMillis() - COMPLETED_TASK_RETENTION_MILLIS;
        forwardSyncTaskMapper.deleteCompletedOlderThan(cutoff);
        for (String operationId : forwardSyncTaskMapper.selectSettledRetargets(cutoff, RETRY_BATCH_SIZE)) {
            forwardSyncTaskMapper.deleteByOperationId(operationId);
        }
    }

    /** Only active operations are included; completed history is kept out of list responses. */
    public Map<Long, ForwardSyncSummary> activeSummaries(Collection<Long> forwardIds) {
        if (forwardIds == null || forwardIds.isEmpty()) return Collections.emptyMap();
        Set<Long> wanted = new LinkedHashSet<>(forwardIds);
        Map<Long, ForwardSyncSummary> result = new LinkedHashMap<>();
        List<Long> ids = new ArrayList<>(wanted);
        for (int start = 0; start < ids.size(); start += 500) {
            for (ForwardSyncSummary summary : forwardSyncTaskMapper.selectActiveSummaries(
                    ids.subList(start, Math.min(start + 500, ids.size())))) {
                ForwardSyncSummary existing = result.get(summary.getForwardId());
                if (existing == null || value(summary.getLatestTime()) > value(existing.getLatestTime())) {
                    result.put(summary.getForwardId(), summary);
                }
            }
        }
        return result;
    }

    public void dispatchReadyForOperation(String operationId) {
        if (operationId == null) return;
        long now = System.currentTimeMillis();
        List<ForwardSyncTask> ready = new ArrayList<>();
        for (ForwardSyncTask task : forwardSyncTaskMapper.selectByOperationId(operationId)) {
            if (!TASK_PENDING.equals(task.getTaskStatus())) continue;
            long retryTime = value(task.getNextRetryTime());
            // Catch a connection that arrived between the request and its commit.
            if (retryTime == WAIT_FOR_CONNECTION && WebSocketServer.nodeConnectionIdentity(task.getNodeId()) != null) {
                forwardSyncTaskMapper.wakeRetarget(task.getId(), now);
                retryTime = now;
            }
            if (retryTime <= now) ready.add(task);
        }
        dispatch(ready);
    }

    private void dispatch(List<ForwardSyncTask> tasks) {
        if (tasks == null) return;
        for (ForwardSyncTask task : tasks) {
            if (task == null || task.getId() == null) continue;
            long now = System.currentTimeMillis();
            if (forwardSyncTaskMapper.claim(task.getId(), now) != 1) continue;
            try {
                forwardSyncTaskExecutor.execute(task.getId());
            } catch (TaskRejectedException exception) {
                forwardSyncTaskMapper.markRetry(task.getId(), "节点同步执行器繁忙", now + 5_000L, now);
            } catch (RuntimeException exception) {
                forwardSyncTaskMapper.markRetry(task.getId(), "节点同步任务调度失败", now + 5_000L, now);
            }
        }
    }

    private void executeRetarget(ForwardSyncTask task, long now) {
        Long nodeId = task.getNodeId();
        Forward forward = forwardService.getById(task.getForwardId());
        Tunnel tunnel = forward == null ? null : tunnelService.getById(forward.getTunnelId());
        if (tunnel == null || !Objects.equals(tunnel.getType(), 1)
                || !Objects.equals(forward.getStatus(), ForwardStatus.ACTIVE)
                || !ingressNodeResolver.isIngressNode(tunnel, nodeId)) {
            forwardSyncTaskMapper.markCancelled(task.getId(), now);
            return;
        }
        String connection = WebSocketServer.nodeConnectionIdentity(nodeId);
        if (connection == null) {
            parkRetarget(task, now);
            return;
        }
        String denied = resumeDeniedReason(forward, tunnel);
        if (denied != null) {
            self.queueSafetyPause(forward.getId());
            return;
        }
        UserTunnel grant = findUserTunnel(forward);
        String serviceName = forward.getId() + "_" + forward.getUserId() + "_" + (grant == null ? 0 : grant.getId());
        Integer limiter = grant == null ? null : grant.getSpeedId();
        var policy = userProtocolPolicyService.forForward(forward);
        GostDto result = GostUtil.UpdateService(nodeId, serviceName, forward.getInPort(), limiter, forward.getRemoteAddr(),
                tunnel.getType(), tunnel, forward.getStrategy(), forward.getInterfaceName(), policy, forward.getProxyProtocol());
        if (isNotFound(result) && limiter == null && WebSocketServer.nodeConnectionIdentity(nodeId) != null) {
            result = updateAvailableProtocols(task, forward, tunnel, grant, serviceName, policy);
        }
        if (isSuccess(result)) {
            if (forwardSyncTaskMapper.markSucceeded(task.getId(), now) == 1) {
                List<ForwardSyncTask> tasks = forwardSyncTaskMapper.selectByOperationId(task.getOperationId());
                if (tasks.stream().noneMatch(t -> TASK_PENDING.equals(t.getTaskStatus()) || TASK_RUNNING.equals(t.getTaskStatus()))) {
                    forwardSyncTaskMapper.deleteByOperationId(task.getOperationId());
                }
            }
        } else if (WebSocketServer.nodeConnectionIdentity(nodeId) == null) {
            parkRetarget(task, now);
        } else {
            String error = endpointError("更新入口目标", result);
            forwardSyncTaskMapper.markRetry(task.getId(), error, nextRetryTime(task, now, error), now);
        }
    }

    private void parkRetarget(ForwardSyncTask task, long now) {
        if (forwardSyncTaskMapper.parkRetarget(task.getId(), now) == 1
                && WebSocketServer.nodeConnectionIdentity(task.getNodeId()) != null) {
            // Inventory may have completed just before we parked this row.
            forwardSyncTaskMapper.wakeRetarget(task.getId(), now);
        }
    }

    private GostDto updateAvailableProtocols(ForwardSyncTask task, Forward forward, Tunnel tunnel,
                                             UserTunnel grant, String serviceName, com.alibaba.fastjson2.JSONObject policy) {
        Long nodeId = task.getNodeId();
        GostDto result = null;
        for (String protocol : List.of("tcp", "udp")) {
            result = GostUtil.UpdateService(nodeId, serviceName, forward.getInPort(), null, forward.getRemoteAddr(),
                    tunnel.getType(), tunnel, forward.getStrategy(), forward.getInterfaceName(), policy,
                    forward.getProxyProtocol(), List.of(protocol));
            String name = "service " + serviceName + "_" + protocol;
            if (result != null && (name + " not found").equals(result.getMsg())) {
                String legacyError = userTunnelAliasService.removeLegacyOnNode(nodeId, forward, tunnel, grant, true);
                if (legacyError != null) {
                    result.setMsg(legacyError);
                    return result;
                }
                result = GostUtil.AddMissingService(nodeId, serviceName, forward.getInPort(), null, forward.getRemoteAddr(),
                        tunnel.getType(), tunnel, forward.getStrategy(), forward.getInterfaceName(), policy,
                        "tcp".equals(protocol), "udp".equals(protocol), forward.getProxyProtocol());
            }
            if (!isSuccess(result)) return result;
        }
        return result;
    }

    private String executeEndpoint(ForwardSyncTask task, Forward forward) {
        Tunnel tunnel = tunnelService.getById(forward.getTunnelId());
        if (tunnel == null) return "隧道不存在";
        if (task.getNodeId() == null) return "节点不存在";

        if (ENDPOINT_INGRESS.equals(task.getEndpoint())) {
            return executeIngress(task, forward, tunnel);
        }
        if (ENDPOINT_EGRESS.equals(task.getEndpoint())) {
            if (!Objects.equals(tunnel.getType(), TUNNEL_TYPE_TUNNEL_FORWARD)) return null;
            return executeEgress(task, forward, tunnel);
        }
        return "未知同步节点类型";
    }

    private String executeIngress(ForwardSyncTask task, Forward forward, Tunnel tunnel) {
        return executeWithLegacyNames(task, forward, tunnel, true);
    }

    private String executeEgress(ForwardSyncTask task, Forward forward, Tunnel tunnel) {
        return executeWithLegacyNames(task, forward, tunnel, false);
    }

    private String executeWithLegacyNames(ForwardSyncTask task, Forward forward, Tunnel tunnel, boolean ingress) {
        if (ingress && OPERATION_RESUME.equals(task.getOperation())) {
            GostDto denied = GostUtil.CheckForwardProxyProtocolSupport(task.getNodeId(), forward.getProxyProtocol());
            if (denied != null) return endpointError("恢复入口 Proxy Protocol", denied);
        }
        UserTunnel grant = findUserTunnel(forward);
        if (OPERATION_RESUME.equals(task.getOperation())) {
            String error = userTunnelAliasService.removeLegacyOnNode(task.getNodeId(), forward, tunnel, grant, ingress);
            if (error != null) return error;
        }
        String recordedName = task.getServiceName();
        String canonical = forward.getId() + "_" + forward.getUserId() + "_" + (grant == null ? 0 : grant.getId());
        Set<String> names = new LinkedHashSet<>();
        if (!OPERATION_RESUME.equals(task.getOperation())) names.addAll(userTunnelAliasService.legacyNames(forward, grant));
        names.add(canonical);
        if (!OPERATION_RESUME.equals(task.getOperation())) names.add(recordedName);
        try {
            for (String name : names) {
                task.setServiceName(name);
                String error = ingress ? executeIngressName(task, forward, tunnel) : executeEgressName(task, forward, tunnel);
                if (error != null) return error;
            }
            return null;
        } finally {
            task.setServiceName(recordedName);
        }
    }

    private String executeIngressName(ForwardSyncTask task, Forward forward, Tunnel tunnel) {
        GostDto result;
        if (OPERATION_PAUSE.equals(task.getOperation())) {
            result = GostUtil.PauseService(task.getNodeId(), task.getServiceName());
            return successOrAlreadyAbsent(result) ? null : endpointError("暂停入口服务", result);
        }
        if (OPERATION_DELETE.equals(task.getOperation())) {
            return deleteIngress(task.getNodeId(), task.getServiceName(),
                    Objects.equals(tunnel.getType(), TUNNEL_TYPE_TUNNEL_FORWARD));
        }

        com.alibaba.fastjson2.JSONObject policy = userProtocolPolicyService.forForward(forward);
        result = GostUtil.SetUserProtocolPolicy(task.getNodeId(), List.of(task.getServiceName() + "_tcp",
                task.getServiceName() + "_udp"), policy);
        if (!isSuccess(result) && !isNotFound(result)
                && com.admin.common.service.UserProtocolPolicyService.restricted(policy)) {
            return endpointError("同步用户协议限制", result);
        }
        result = GostUtil.ResumeService(task.getNodeId(), task.getServiceName());
        if (isSuccess(result)) return null;
        if (!isNotFound(result)) return endpointError("恢复入口服务", result);
        return recreateIngress(task, forward, tunnel);
    }

    private String executeEgressName(ForwardSyncTask task, Forward forward, Tunnel tunnel) {
        GostDto result;
        if (OPERATION_PAUSE.equals(task.getOperation())) {
            result = GostUtil.PauseRemoteService(task.getNodeId(), task.getServiceName());
            return successOrAlreadyAbsent(result) ? null : endpointError("暂停出口服务", result);
        }
        if (OPERATION_DELETE.equals(task.getOperation())) {
            return deleteEgress(task.getNodeId(), task.getServiceName());
        }
        result = GostUtil.ResumeRemoteService(task.getNodeId(), task.getServiceName());
        if (isSuccess(result)) return null;
        if (!isNotFound(result)) return endpointError("恢复出口服务", result);
        result = GostUtil.AddRemoteService(task.getNodeId(), task.getServiceName(), forward.getOutPort(),
                forward.getRemoteAddr(), tunnel.getProtocol(), forward.getStrategy(), forward.getInterfaceName());
        return isSuccess(result) ? null : endpointError("重建出口服务", result);
    }

    private String deleteIngress(Long nodeId, String name, boolean deleteChain) {
        // Older Agents preflight a delete batch and abort the whole batch if
        // either protocol is absent. Singleton batches let the remaining side
        // be removed and make retry after a lost ACK safe.
        for (String protocol : List.of("tcp", "udp")) {
            GostDto result = GostUtil.DeleteServiceProtocol(nodeId, name, protocol);
            if (!deletedOrPreciselyAbsent(result, "service", name + "_" + protocol)) {
                return endpointError("删除入口 " + protocol.toUpperCase() + " 服务", result);
            }
        }
        if (deleteChain) {
            GostDto result = GostUtil.DeleteChains(nodeId, name);
            if (!deletedOrPreciselyAbsent(result, "chain", name + "_chains")) {
                return endpointError("删除入口链", result);
            }
        }
        return null;
    }

    private String deleteEgress(Long nodeId, String name) {
        GostDto result = GostUtil.DeleteRemoteService(nodeId, name);
        return deletedOrPreciselyAbsent(result, "service", name + "_tls")
                ? null : endpointError("删除出口服务", result);
    }

    private boolean deletedOrPreciselyAbsent(GostDto result, String kind, String target) {
        if (result == null || result.getMsg() == null) return false;
        String message = result.getMsg().trim();
        return "OK".equalsIgnoreCase(message) || (kind + " " + target + " not found").equals(message);
    }

    private String recreateIngress(ForwardSyncTask task, Forward forward, Tunnel tunnel) {
        List<String> missing = new ArrayList<>();
        for (String protocol : List.of("tcp", "udp")) {
            GostDto state = GostUtil.ResumeServiceProtocol(task.getNodeId(), task.getServiceName(), protocol);
            if (isSuccess(state)) continue;
            String target = "service " + task.getServiceName() + "_" + protocol;
            String message = state == null ? null : state.getMsg();
            // Resume preflight in enhanced Agents checks saved configuration before the registry.
            if (!(target + " not found").equals(message)
                    && !(target + " configuration not found").equals(message)) {
                return endpointError("确认入口 " + protocol + " 服务", state);
            }
            missing.add(protocol);
        }
        if (missing.isEmpty()) return null;
        if (Objects.equals(tunnel.getType(), TUNNEL_TYPE_TUNNEL_FORWARD)) {
            String remoteAddress = formatAddress(tunnel.getOutIp(), forward.getOutPort());
            GostDto chainResult = GostUtil.UpdateChains(task.getNodeId(), task.getServiceName(), remoteAddress,
                    tunnel.getProtocol(), tunnel.getInterfaceName());
            if (isNotFound(chainResult)) {
                chainResult = GostUtil.AddChains(task.getNodeId(), task.getServiceName(), remoteAddress,
                        tunnel.getProtocol(), tunnel.getInterfaceName());
            }
            if (!isSuccess(chainResult)) return endpointError("重建入口链", chainResult);
        }
        UserTunnel userTunnel = findUserTunnel(forward);
        Integer limiter = userTunnel == null ? null : userTunnel.getSpeedId();
        String interfaceName = Objects.equals(tunnel.getType(), TUNNEL_TYPE_TUNNEL_FORWARD)
                ? null : forward.getInterfaceName();
        for (String protocol : missing) {
            GostDto serviceResult = GostUtil.AddMissingService(task.getNodeId(), task.getServiceName(), forward.getInPort(),
                    limiter, forward.getRemoteAddr(), tunnel.getType(), tunnel, forward.getStrategy(), interfaceName,
                    userProtocolPolicyService.forForward(forward), "tcp".equals(protocol), "udp".equals(protocol), forward.getProxyProtocol());
            // A previous command may have succeeded while its ACK was lost.
            if (serviceResult != null && ("service " + task.getServiceName() + "_" + protocol + " already exists").equals(serviceResult.getMsg())) {
                serviceResult = GostUtil.ResumeServiceProtocol(task.getNodeId(), task.getServiceName(), protocol);
            }
            if (!isSuccess(serviceResult)) return endpointError("重建入口 " + protocol + " 服务", serviceResult);
        }
        return null;
    }

    private void finalizeIfComplete(String operationId) {
        List<ForwardSyncTask> tasks = forwardSyncTaskMapper.selectByOperationId(operationId);
        if (tasks.isEmpty() || tasks.stream().anyMatch(task -> !TASK_SUCCEEDED.equals(task.getTaskStatus()))) {
            return;
        }
        ForwardSyncTask representative = tasks.get(0);
        if (OPERATION_DELETE.equals(representative.getOperation())) {
            // The scheduled finalizer provides a short tail-report window.
            return;
        }
        Forward forward = forwardService.getById(representative.getForwardId());
        if (forward == null || !Objects.equals(forward.getStatus(), ForwardStatus.SYNCING)) return;
        if (OPERATION_RESUME.equals(representative.getOperation())) {
            Tunnel tunnel = tunnelService.getById(forward.getTunnelId());
            String denied = tunnel == null ? "隧道不存在" : resumeDeniedReason(forward, tunnel);
            if (denied != null) {
                log.warn("转发 {} 同步恢复后不再符合运行条件: {}，将补偿暂停", forward.getId(), denied);
                self.queueSafetyPause(forward.getId());
                return;
            }
        }

        long now = System.currentTimeMillis();
        UpdateWrapper<Forward> update = new UpdateWrapper<>();
        update.eq("id", forward.getId()).eq("status", ForwardStatus.SYNCING)
                .set("status", representative.getTargetStatus()).set("updated_time", now);
        if (Objects.equals(representative.getTargetStatus(), ForwardStatus.PAUSED)) {
            update.set("flow_grace_until", now + PAUSE_FLOW_GRACE_MILLIS);
        } else {
            update.set("flow_grace_until", null);
        }
        forwardService.update(null, update);
    }

    @Transactional
    public void finalizeDelete(String operationId) {
        List<ForwardSyncTask> tasks = forwardSyncTaskMapper.selectByOperationId(operationId);
        if (tasks.isEmpty() || tasks.stream().anyMatch(task -> !TASK_SUCCEEDED.equals(task.getTaskStatus()))) return;
        ForwardSyncTask representative = tasks.get(0);
        Forward forward = forwardService.getById(representative.getForwardId());
        if (forward == null) {
            forwardSyncTaskMapper.deleteByOperationId(operationId);
            return;
        }
        if (!Objects.equals(forward.getStatus(), ForwardStatus.DELETING)) return;
        if (forwardService.removeById(forward.getId())) {
            // Release only after every endpoint has acknowledged deletion and
            // the tail-flow grace window has elapsed.
            forwardPortReservationService.releaseAll(forward.getId());
            forwardSyncTaskMapper.deleteByOperationId(operationId);
        }
    }

    private boolean isStillDesired(ForwardSyncTask task, Forward forward) {
        return OPERATION_DELETE.equals(task.getOperation())
                ? Objects.equals(forward.getStatus(), ForwardStatus.DELETING)
                : Objects.equals(forward.getStatus(), ForwardStatus.SYNCING);
    }

    /**
     * A resume command may finish just after entitlement enforcement cancelled
     * it. Re-queueing the compensating pause ensures that such a late node ACK
     * can never leave the database claiming a safely paused service.
     */
    private void compensateCancelledCommand(ForwardSyncTask task, Forward forward) {
        if (OPERATION_RESUME.equals(task.getOperation()) && forwardService.getById(task.getForwardId()) == null) {
            self.queueLateCleanup(task);
            return;
        }
        if (!OPERATION_RESUME.equals(task.getOperation()) || forward == null
                || !Objects.equals(forward.getStatus(), ForwardStatus.SYNCING)) {
            return;
        }
        log.warn("转发 {} 的已取消恢复命令在节点上晚到，重新下发安全暂停", forward.getId());
        self.queueSafetyPause(forward.getId());
    }

    private String resumeDeniedReason(Forward forward, Tunnel tunnel) {
        if (!Objects.equals(tunnel.getStatus(), ForwardStatus.ACTIVE)) return "隧道已禁用，无法恢复服务";
        User owner = userService.getById(forward.getUserId());
        if (owner == null) return "转发归属用户不存在";
        if (!Objects.equals(owner.getStatus(), 1)) return "转发所属用户已禁用";
        if (Objects.equals(owner.getRoleId(), 0)) return null;
        if (tunnel.getOwnerUserId() != null && !Objects.equals(tunnel.getOwnerUserId(), owner.getId())) {
            return "隧道归属已变化";
        }
        long now = System.currentTimeMillis();

        UserTunnel userTunnel = findUserTunnel(forward);
        if (userTunnel == null) return "转发所属用户没有该隧道权限";
        if (!Objects.equals(userTunnel.getStatus(), 1)) return "转发所属用户的隧道权限已禁用";
        if (userTunnel.getExpTime() != null && userTunnel.getExpTime() <= now) return "转发所属用户的隧道权限已到期";
        return hasRemainingQuota(userTunnel.getFlow(), userTunnel.getInFlow(), userTunnel.getOutFlow())
                ? null : "转发所属用户的隧道流量已用完";
    }

    private boolean hasRemainingQuota(Long quotaGb, Long inbound, Long outbound) {
        if (quotaGb == null || quotaGb <= 0) return false;
        try {
            long used = Math.addExact(inbound == null ? 0 : inbound, outbound == null ? 0 : outbound);
            return used < Math.multiplyExact(quotaGb, 1024L * 1024 * 1024L);
        } catch (ArithmeticException exception) {
            return false;
        }
    }

    private ForwardSyncTask newTask(String operationId, Forward forward, Long nodeId, String endpoint,
                                    String operation, String serviceName, int targetStatus, long now) {
        ForwardSyncTask task = new ForwardSyncTask();
        task.setOperationId(operationId);
        task.setForwardId(forward.getId());
        task.setNodeId(nodeId);
        task.setEndpoint(endpoint);
        task.setOperation(operation);
        task.setServiceName(serviceName);
        task.setTargetStatus(targetStatus);
        task.setTaskStatus(TASK_PENDING);
        task.setAttempts(0);
        task.setNextRetryTime(now);
        task.setCreatedTime(now);
        task.setUpdatedTime(now);
        task.setStatus(1);
        return task;
    }

    private UserTunnel findUserTunnel(Forward forward) {
        if (forward == null || forward.getUserId() == null || forward.getTunnelId() == null) return null;
        return userTunnelService.getOne(new QueryWrapper<UserTunnel>()
                .eq("user_id", forward.getUserId()).eq("tunnel_id", forward.getTunnelId()), false);
    }

    private String serviceName(Forward forward) {
        UserTunnel userTunnel = findUserTunnel(forward);
        int userTunnelId = userTunnel == null || userTunnel.getId() == null ? 0 : userTunnel.getId();
        return forward.getId() + "_" + forward.getUserId() + "_" + userTunnelId;
    }

    private long nextRetryTime(ForwardSyncTask task, long now) {
        int attempts = (task == null || task.getAttempts() == null ? 0 : task.getAttempts()) + 1;
        int exponent = Math.min(6, Math.max(0, attempts - 1));
        long delay = Math.min(5 * 60 * 1000L, 5_000L * (1L << exponent));
        return now + delay;
    }

    private long nextRetryTime(ForwardSyncTask task, long now, String failure) {
        long next = nextRetryTime(task, now);
        // A transient outbound socket can disappear at any time. Keep the
        // durable operation, but do not leave a freed port idle for five minutes.
        return failure != null && failure.toLowerCase(java.util.Locale.ROOT).contains("address already in use")
                ? Math.min(next, now + 30_000L) : next;
    }

    private boolean isSuccess(GostDto result) {
        return result != null && "OK".equalsIgnoreCase(result.getMsg());
    }

    private boolean successOrAlreadyAbsent(GostDto result) {
        return isSuccess(result) || isNotFound(result);
    }

    private boolean isNotFound(GostDto result) {
        return result != null && result.getMsg() != null
                && result.getMsg().toLowerCase().contains("not found");
    }

    private String endpointError(String action, GostDto result) {
        return action + "失败：" + safeMessage(result == null ? null : result.getMsg(), "无响应");
    }

    private String formatAddress(String host, Integer port) {
        return GostUtil.formatAddress(host, port);
    }

    private long value(Long value) {
        return value == null ? 0L : value;
    }

    private String safeMessage(String value, String fallback) {
        String message = value == null ? "" : value.replaceAll("[\\r\\n]+", " ").trim();
        if (message.isEmpty()) message = fallback;
        return message.length() > 480 ? message.substring(0, 480) : message;
    }

    private R queued(String message, String operationId, int endpointCount) {
        R result = R.ok();
        result.setMsg(message);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("operationId", operationId);
        data.put("endpointCount", endpointCount);
        result.setData(data);
        return result;
    }

    private void runAfterCommit(Runnable callback) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            callback.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronizationAdapter() {
            @Override
            public void afterCommit() {
                callback.run();
            }
        });
    }
}
