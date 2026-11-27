package com.admin.common.constants;

/** Compatibility values for the ordinary account columns in older databases. */
public final class AccountAccess {
    public static final int SELF_REGISTERED_ROLE_ID = 2;
    public static final long NO_EXPIRY = 253_402_300_799_999L;
    public static final long NO_TRAFFIC_LIMIT_GB = Long.MAX_VALUE / (1L << 30);
    public static final int NO_FORWARD_LIMIT = Integer.MAX_VALUE;

    private AccountAccess() {}

    public static boolean isSelfRegistered(Integer roleId) {
        return roleId != null && roleId == SELF_REGISTERED_ROLE_ID;
    }
}
