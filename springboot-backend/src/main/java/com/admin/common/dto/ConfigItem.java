package com.admin.common.dto;


import lombok.Data;

@Data
public class ConfigItem {
    private String name;
    private RuntimeStatus status;

    @Data
    public static class RuntimeStatus {
        private Long activeConnections;
        private RuntimeStats stats;
    }

    @Data
    public static class RuntimeStats {
        private Long currentConns;
    }
}


