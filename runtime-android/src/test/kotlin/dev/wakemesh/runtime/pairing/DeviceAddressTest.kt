package dev.wakemesh.runtime.pairing

import java.net.InetAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class DeviceAddressTest {
    @Test
    fun `a literal address is accepted as it is`() {
        listOf("192.0.2.7", "10.0.0.255", "2001:db8::7", "2001:DB8:0:0:0:0:0:7", "fd00::", "::1", "1:2:3:4:5:6:7::").forEach {
            assertEquals(InetAddress.getByName(it), deviceAddress(it), it)
        }
    }

    @Test
    fun `names and broken addresses are refused`() {
        listOf(
            "", " ", "localhost", "example.com", "192.0.2", "192.0.2.256", "192.0.2.07", "192.0.2.7 ", "192.0.2.7:80", "3221226007",
            ":", ":::", "1:2:3:4:5:6:7", "1:2:3:4:5:6:7:8:9", "1:2:3:4:5:6:7:8::", "1::2::3", "2001:db8::12345", "2001:db8::g",
            ":1:2:3:4:5:6:7", "1:2:3:4:5:6:7:", "::ffff:192.0.2.7", "a.b:c:d", "[2001:db8::7]", "2001:db8::7%wlan0",
        ).forEach { assertFalse(isDeviceAddress(it), it) }
    }

    @Test
    fun `an address of no single device is refused`() {
        listOf("0.0.0.0", "255.255.255.255", "224.0.0.251", "169.254.1.1", "::", "ff02::fb", "fe80::1", "::ffff:e000:fb", "::ffff:ffff:ffff").forEach {
            assertFalse(isDeviceAddress(it), it)
        }
    }
}
