package com.admin.common.dto;

import lombok.Data;

/**
 * <p>
 * 转发信息及关联隧道信息DTO
 * </p>
 *
 * @author QAQ
 * @since 2025-06-03
 */
@Data
public class ForwardWithTunnelDto {
    
    /**
     * 转发记录ID
     */
    private Long id;
    

    /**
     * 转发名称
     */
    private String name;
    

    /**
     * 入口端口
     */
    private Integer inPort;

    /**
     * 远程地址
     */
    private String remoteAddr;

    /** Optional hosting record selected when the rule was created. */
    private Long vpsHostId;
    private String vpsHostName;
    private String vpsHostOrigin;
    private Integer vpsHostStatus;
    
    /**
     * 转发状态
     */
    private Integer status;
    
    /**
     * 创建时间
     */
    private Long createdTime;
    
    /**
     * 更新时间
     */
    private Long updatedTime;
    
    // 以下为隧道相关字段
    
    /**
     * 隧道名称
     */
    private String tunnelName;
    
    /**
     * 入口IP
     */
    private String inIp;

    /**
     * The ingress domain assigned to this forward's owner for the tunnel.
     * It is null when the owner is intentionally assigned the raw ingress
     * address, or when no active assigned domain is available.
     */
    private String entryDomain;

    private String entryAddressMode;

    private String userName;


    /**
     * 用户ID
     */
    private Integer userId;
    /**
     * 隧道ID
     */
    private Integer tunnelId;

    /**
     * 入站流量（字节）
     */
    private Long inFlow;
    
    /**
     * 出站流量（字节）
     */
    private Long outFlow;

    private String strategy;

    private Integer proxyProtocol;

    private Integer inx;

    private String interfaceName;

    /** Current durable node-operation state, omitted for settled forwards. */
    private String syncOperation;
    private String syncState;
    private String syncError;
    private Integer syncCompleted;
    private Integer syncTotal;
}
