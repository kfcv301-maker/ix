package com.admin.common.dto;

import lombok.Data;
import jakarta.validation.constraints.NotNull;

@Data
public class UserTunnelDto {
    private String tlsPolicy;
    private Boolean allowUdp;
    
    @NotNull(message = "用户ID不能为空")
    private Integer userId;
    
    @NotNull(message = "隧道ID不能为空")
    private Integer tunnelId;
    
    private Long flow;
    
    private Integer num;
    
    /**
     * 流量重置时间（时间戳）
     */
    private Long flowResetTime;
    
    /**
     * 到期时间（时间戳）
     */
    private Long expTime;
    
    /**
     * 限速规则ID（可选，null表示不限速）
     */
    private Integer speedId;

    /** NONE / DEFAULT / CUSTOM. Omitted values remain compatible as NONE. */
    private String entryAddressMode;

    /** Required only when entryAddressMode is CUSTOM. */
    private Long entryDomainId;
}
