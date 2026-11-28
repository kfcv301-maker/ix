package com.admin.common.utils;

import com.admin.common.service.AirportAddressPolicy;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/** Validates the same numeric addresses that Agents will dial, without hostname resolution. */
public final class PublicForwardTargets {
    private static final Pattern PORT = Pattern.compile("[1-9][0-9]{0,4}");
    private static final String INVALID_TARGET = "转发目标必须是带端口的公网 IP，IPv6 请使用 [地址]:端口";

    private PublicForwardTargets() {}

    public static String normalize(String value) {
        if (value == null || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(INVALID_TARGET);
        }

        StringJoiner addresses = new StringJoiner(",");
        for (String part : value.split(",", -1)) {
            String target = part.strip();
            int separator = target.lastIndexOf(':');
            if (separator <= 0 || !validPort(target.substring(separator + 1))) {
                throw new IllegalArgumentException(INVALID_TARGET);
            }
            String host = target.substring(0, separator);
            boolean ipv6 = host.startsWith("[") && host.endsWith("]");
            InetAddress address = AirportAddressPolicy.literal(ipv6 ? host.substring(1, host.length() - 1) : host);
            boolean expectedFamily = ipv6 ? address instanceof Inet6Address : address instanceof Inet4Address;
            if (!expectedFamily || !AirportAddressPolicy.publicAddress(address)
                    || "168.63.129.16".equals(host)) { // Azure platform virtual IP.
                throw new IllegalArgumentException(INVALID_TARGET);
            }
            addresses.add(target);
        }
        return addresses.toString();
    }

    public static boolean isValid(String targets) {
        try {
            normalize(targets);
            return true;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private static boolean validPort(String value) {
        return PORT.matcher(value).matches() && Integer.parseInt(value) <= 65535;
    }
}
