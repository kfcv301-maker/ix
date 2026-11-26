package com.admin.common.constants;

/** Compatibility values for the required columns in older panel databases. */
public final class AccountAccess {
    public static final long NO_EXPIRY = 253_402_300_799_999L;
    public static final long NO_TRAFFIC_LIMIT_GB = Long.MAX_VALUE / (1L << 30);
    public static final int NO_FORWARD_LIMIT = Integer.MAX_VALUE;
    public static final long NO_FLOW_RESET = 0L;

    private AccountAccess() {
    }
}
