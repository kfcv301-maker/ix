package com.admin.common.dto;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import lombok.Data;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Positive;

@Data
public class ForwardUpdateDto {
    
    @NotNull(message = "ID不能为空")
    private Long id;
    
    @NotNull(message = "用户ID不能为空")
    private Integer userId;
    
    @NotBlank(message = "转发名称不能为空")
    private String name;
    
    @NotNull(message = "隧道ID不能为空")
    private Integer tunnelId;
    
    @NotBlank(message = "远程地址不能为空")
    private String remoteAddr;

    /**
     * Optional hosted VPS used as this forwarding rule's target. Omitted
     * values preserve legacy associations when an older client edits a rule.
     */
    @Positive(message = "关联 VPS ID必须为正数")
    private Long vpsHostId;

    /** Explicitly removes a previously associated hosted VPS. */
    private Boolean clearVpsHost;

    private String strategy;

    /** Omitted values preserve the existing setting for older clients. */
    @Min(value = 0, message = "Proxy Protocol 仅支持关闭、v1 或 v2")
    @Max(value = 3, message = "Proxy Protocol 仅支持关闭、v1、v2 或 v2 来源兼容")
    private Integer proxyProtocol;
    
    /**
     * 入口端口（可选，为空时自动分配）
     */
    @Min(value = 1, message = "端口号不能小于1")
    @Max(value = 65535, message = "端口号不能大于65535")
    private Integer inPort;

    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String interfaceName;
}
