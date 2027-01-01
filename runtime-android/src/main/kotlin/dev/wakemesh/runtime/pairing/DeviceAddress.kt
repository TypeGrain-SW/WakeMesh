package dev.wakemesh.runtime.pairing

import dev.wakemesh.channel.pairing.isAddress
import java.net.InetAddress

private const val GROUPS = 8
private val GROUP = Regex("[0-9a-fA-F]{1,4}")

/** Whether a typed text can be the address of a device. It must be a number: names are not looked up. */
fun isDeviceAddress(text: String): Boolean = deviceAddress(text) != null

/**
 * The address that [text] means, or null. Never causes a DNS request. An address that belongs to no single device,
 * or has a meaning only together with an interface of this one, is not accepted.
 */
internal fun deviceAddress(text: String): InetAddress? {
    val bytes = (if (':' in text) ipv6(text) else ipv4(text)) ?: return null
    return InetAddress.getByAddress(bytes).takeUnless {
        it.isAnyLocalAddress || it.isMulticastAddress || it.isLinkLocalAddress || it.address.all { byte -> byte == 0xFF.toByte() }
    }
}

private fun ipv4(text: String): ByteArray? =
    if (isAddress(text)) text.split('.').map { it.toInt().toByte() }.toByteArray() else null

/** Hexadecimal groups, with at most one "::". No zone and no IPv4 inside. */
private fun ipv6(text: String): ByteArray? {
    val halves = text.split("::").map { if (it.isEmpty()) emptyList() else it.split(':') }
    val missing = GROUPS - halves.sumOf { it.size }
    val isWhole = when (halves.size) {
        1 -> missing == 0
        2 -> missing >= 1
        else -> false
    }
    if (!isWhole || !halves.flatten().all(GROUP::matches)) return null
    val groups = halves.first() + List(missing) { "0" } + halves.drop(1).flatten()
    return groups.flatMap { group -> group.toInt(16).let { listOf((it shr 8).toByte(), it.toByte()) } }.toByteArray()
}
