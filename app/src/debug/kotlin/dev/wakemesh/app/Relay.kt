package dev.wakemesh.app

import dev.wakemesh.runtime.cloud.CloudServer
import java.net.URI

/** Only a build that was made with the address of the closed test relay knows one. */
internal fun cloudServer(): CloudServer? =
    BuildConfig.RELAY.ifEmpty { null }?.let { CloudServer(URI(it), BuildConfig.RELAY_KEY.ifEmpty { null }) }
