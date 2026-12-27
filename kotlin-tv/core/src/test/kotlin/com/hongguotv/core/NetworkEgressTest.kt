// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.net.InetAddress
import java.net.UnknownHostException
import org.junit.Assert.*
import org.junit.Test

class NetworkEgressTest {
    @Test fun automaticKeepsSystemOrderAndManualFilteringPreservesEveryV4Fallback() {
        val first = InetAddress.getByName("192.0.2.1")
        val second = InetAddress.getByName("192.0.2.2")
        val v6 = InetAddress.getByName("2001:db8::1")
        val mixed = listOf(v6, first, second)
        assertSame(mixed, NetworkEgress.selectAddresses("list.test", mixed, NetworkProtocol.AUTO))
        assertEquals(listOf(first, second), NetworkEgress.selectAddresses("list.test", mixed, NetworkProtocol.IPV4))
        assertThrows(UnknownHostException::class.java) {
            NetworkEgress.selectAddresses("list.test", listOf(v6), NetworkProtocol.IPV4)
        }
    }
}
