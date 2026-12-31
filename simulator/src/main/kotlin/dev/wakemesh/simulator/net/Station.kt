package dev.wakemesh.simulator.net

import dev.wakemesh.domain.model.DeviceId

/** Test aliases of RFC section 2. The device ID is a synthetic UUID, the same as in the fixtures. */
enum class Station(number: Int) {
    P(1),
    B(2),
    O(3),
    ;

    val id = DeviceId("20000000-0000-4000-8000-00000000000$number")

    companion object {
        private val byId = entries.associateBy { it.id }

        fun of(id: DeviceId): Station? = byId[id]

        /** Alias for the trace; unknown devices are not identified. */
        fun alias(id: DeviceId): String = byId[id]?.name ?: "?"
    }
}
