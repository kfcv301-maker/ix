package com.admin.common.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PublicForwardTargetsTest {
    @Test void acceptsPublicIpv4Ipv6AndNormalizesCommaSeparators() {
        assertEquals("1.1.1.1:53,[2606:4700:4700::1111]:443,8.8.8.8:65535",
                PublicForwardTargets.normalize(" 1.1.1.1:53, [2606:4700:4700::1111]:443 ,8.8.8.8:65535"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "example.test:443", "8.8.8.8", "8.8.8.8:0", "8.8.8.8:65536", "8.8.8.8:0080",
            "8.8.8.8:+80", "8.8.8.8:80/path", "008.008.008.008:80", "8.8.8.8:80,",
            "8.8.8.8:80,,1.1.1.1:80", "8.8.8.8:80,example.test:443", "[8.8.8.8]:80",
            "2606:4700:4700::1111:443", "[2606:4700::1%eth0]:80",
            "0.0.0.0:80", "10.0.0.1:80", "100.100.100.200:80", "127.0.0.1:80",
            "168.63.129.16:80", "169.254.169.254:80", "172.16.0.1:80", "192.168.0.1:80",
            "198.18.0.1:80", "192.0.2.3:80", "224.0.0.1:80", "240.0.0.1:80",
            "[::]:80", "[::1]:80", "[::ffff:0808:0808]:80", "[::ffff:8.8.8.8]:80",
            "[64:ff9b::a00:1]:80", "[2001::1234]:80", "[2001:db8::1]:80",
            "[2002:a00:1::1]:80", "[3fff::1]:80", "[fd00::1]:80", "[fe80::1]:80", "[ff00::1]:80"
    })
    void failsClosedOnNonpublicAddressesAndNoncanonicalAddressFormats(String target) {
        assertThrows(IllegalArgumentException.class, () -> PublicForwardTargets.normalize(target));
    }
}
