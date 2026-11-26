package com.admin.common.dto;

import lombok.Data;

import jakarta.validation.constraints.NotBlank;

@Data
public class UserDto {

    @NotBlank(message = "用户名不能为空")
    private String user;

    @NotBlank(message = "密码不能为空")
    private String pwd;

    private Long flow;

    private Integer num;

    private Long expTime;

    private Long flowResetTime;

    private Integer status;
}
