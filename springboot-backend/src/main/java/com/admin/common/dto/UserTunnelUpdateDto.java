package com.admin.common.dto;

import lombok.Data;
import jakarta.validation.constraints.NotNull;

@Data
public class UserTunnelUpdateDto {
    /** Null retains the existing policy for older API clients. */
    private String tlsPolicy;
    private Boolean allowUdp;
    
    @NotNull(message = "用户隧道权限ID不能为空")
    private Integer id;
    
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

    @NotNull(message = "状态必选")
    private Integer status;
    
    /**
     * 限速规则ID（可选，null表示不限速）
     */
    private Integer speedId;

    /**
     * Optional on update for backwards compatibility. When supplied it must
     * be NONE, DEFAULT, or CUSTOM and is validated against the tunnel pool.
     */
    private String entryAddressMode;

    private Long entryDomainId;
}
