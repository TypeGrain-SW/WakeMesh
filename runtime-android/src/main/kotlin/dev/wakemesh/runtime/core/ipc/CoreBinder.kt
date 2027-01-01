package dev.wakemesh.runtime.core.ipc

import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import android.os.SharedMemory
import android.system.ErrnoException
import android.system.OsConstants
import dev.wakemesh.domain.publicapi.PublicAction
import dev.wakemesh.domain.publicapi.PublicActionResult
import dev.wakemesh.runtime.core.AlarmEdit
import dev.wakemesh.runtime.core.ClientHub
import dev.wakemesh.runtime.core.ConnectResult
import dev.wakemesh.runtime.core.EditResult
import dev.wakemesh.runtime.core.ForeignCallerException
import dev.wakemesh.runtime.core.GroupResult
import dev.wakemesh.runtime.core.PairingCommand
import dev.wakemesh.runtime.core.PrivateEvents
import dev.wakemesh.runtime.core.PrivateView
import dev.wakemesh.runtime.pairing.PairingState
import dev.wakemesh.runtime.security.AuthMethod
import dev.wakemesh.runtime.security.EndReason
import dev.wakemesh.runtime.storage.StorageException
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** Limits a binder thread. The step itself is not cancelled: the queue finishes what it has started. */
private const val CALL_LIMIT_MS = 10_000L

/** Thin Binder shell of [ClientHub]. The UID is read from Binder on every call, never from an argument. */
class CoreBinder(private val hub: ClientHub) : ICore.Stub() {
    override fun openPublic(callback: IPublicCallback): IPublicChannel {
        val closer = Closer()
        val uid = getCallingUid()
        val client = hub.openPublic(uid) { state ->
            closer.closeOnFailure { callback.onState(state.toParcel()) }
        }
        closer.watch(callback.asBinder(), client::close)
        client.recheck(uid)
        return PublicChannel(client)
    }

    override fun openPrivate(callback: IPrivateCallback): IPrivateChannel {
        val closer = Closer()
        val events = object : PrivateEvents {
            override fun onSchedule(sessionId: String, view: PrivateView) =
                closer.closeOnFailure { callback.onSchedule(sessionId, view.toParcel()) }

            override fun onPairing(sessionId: String, state: PairingState) =
                closer.closeOnFailure { callback.onPairing(sessionId, state.toParcel()) }

            override fun onSessionEnded(reason: EndReason) = closer.closeOnFailure { callback.onSessionEnded(reason.name) }
        }
        val client = hub.openPrivate(getCallingUid(), events)
        closer.watch(callback.asBinder(), client::close)
        return PrivateChannel(client)
    }
}

/** Ends a client once its process is gone: by the death notice or by the first failed callback. */
private class Closer {
    private val close = AtomicReference<(() -> Unit)?>(null)

    fun watch(binder: IBinder, onClose: () -> Unit) {
        close.set(onClose)
        try {
            binder.linkToDeath({ run() }, 0)
        } catch (_: RemoteException) {
            run()
        }
    }

    fun closeOnFailure(call: () -> Unit) = try {
        call()
    } catch (_: RemoteException) {
        run()
    }

    private fun run() {
        close.getAndSet(null)?.invoke()
    }
}

private class PublicChannel(private val client: ClientHub.PublicClient) : IPublicChannel.Stub() {
    override fun act(token: String?, action: String?): String {
        val uid = Binder.getCallingUid()
        val known = PublicAction.entries.find { it.name == action }
        if (token == null || known == null) return PublicActionResult.FAILED.name
        return blocking(PublicActionResult.FAILED) { client.act(uid, token, known) }.name
    }

    override fun recheck() = ignoringForeign { client.recheck(Binder.getCallingUid()) }
}

private class PrivateChannel(private val client: ClientHub.PrivateClient) : IPrivateChannel.Stub() {
    override fun beginAuth(manages: Boolean): String? = client.beginAuth(Binder.getCallingUid(), manages)

    override fun finishAuth(requestId: String?, method: String?): String? {
        val known = AuthMethod.entries.find { it.name == method }
        if (requestId == null || known == null) return null
        return client.finishAuth(Binder.getCallingUid(), requestId, known)
    }

    override fun cancelAuth(requestId: String?) =
        ignoringForeign { if (requestId != null) client.cancelAuth(Binder.getCallingUid(), requestId) }

    override fun touch(sessionId: String?) =
        ignoringForeign { if (sessionId != null) client.touch(Binder.getCallingUid(), sessionId) }

    override fun lock() = ignoringForeign { client.lock(Binder.getCallingUid()) }

    override fun hidden() = ignoringForeign { client.hidden(Binder.getCallingUid()) }

    override fun save(sessionId: String?, alarm: AlarmParcel?): String = edit(sessionId, alarm?.toEdit())

    override fun remove(sessionId: String?, alarmId: String?, baseRevision: Long): String =
        edit(sessionId, alarmId?.let { AlarmEdit.Remove(it, baseRevision) })

    override fun setAway(sessionId: String?, returnDate: String?): String {
        val day = dayOf(returnDate)
        return edit(sessionId, if (day == null && returnDate != null) null else AlarmEdit.Away(day))
    }

    override fun skip(sessionId: String?, alarmId: String?, date: String?, skip: Boolean): String {
        val day = dayOf(date)
        return edit(sessionId, if (alarmId == null || day == null) null else AlarmEdit.Skip(alarmId, day, skip))
    }

    private fun dayOf(date: String?): LocalDate? = try {
        date?.let(LocalDate::parse)
    } catch (_: DateTimeParseException) {
        null
    }

    override fun dismissRemoval(sessionId: String?): String {
        val uid = Binder.getCallingUid()
        if (sessionId == null) return EditResult.SESSION_ENDED.name
        return blocking(EditResult.FAILED) { client.dismissRemoval(uid, sessionId) }.name
    }

    override fun pairInvite(sessionId: String?, withCode: Boolean): Boolean =
        pair(sessionId, PairingCommand.Invite(withCode))

    override fun pairByCode(sessionId: String?, code: String?, role: String?, rights: Array<String?>?): Boolean {
        val command = PairingCommand.JoinByCode(
            code = code ?: return false,
            role = stationRole(role) ?: return false,
            rights = memberRights(rights) ?: return false,
        )
        return pair(sessionId, command)
    }

    override fun pairByAddress(
        sessionId: String?,
        address: String?,
        port: Int,
        role: String?,
        rights: Array<String?>?,
    ): Boolean {
        val command = PairingCommand.JoinByAddress(
            address = address ?: return false,
            port = port,
            role = stationRole(role) ?: return false,
            rights = memberRights(rights) ?: return false,
        )
        return pair(sessionId, command)
    }

    override fun pairConfirm(sessionId: String?): Boolean = pair(sessionId, PairingCommand.Confirm)

    override fun pairDecline(sessionId: String?): Boolean = pair(sessionId, PairingCommand.Decline)

    override fun pairCancel(sessionId: String?): Boolean = pair(sessionId, PairingCommand.Cancel)

    /** It may be larger than a Binder transaction. */
    override fun readDiary(sessionId: String?): SharedMemory? {
        val uid = Binder.getCallingUid()
        if (sessionId == null) return null
        val text = blocking(null) { client.readDiary(uid, sessionId) }
        if (text == null || text.isEmpty()) return null
        return try {
            shared(text)
        } catch (_: ErrnoException) {
            null
        }
    }

    override fun removeDevice(sessionId: String?, deviceId: String?): String {
        val uid = Binder.getCallingUid()
        if (sessionId == null) return GroupResult.REFUSED.name
        if (deviceId == null) return GroupResult.FAILED.name
        return blocking(GroupResult.FAILED) { client.removeDevice(uid, sessionId, deviceId) }.name
    }

    override fun forgetDevice(sessionId: String?, deviceId: String?): String {
        val uid = Binder.getCallingUid()
        if (sessionId == null) return GroupResult.REFUSED.name
        if (deviceId == null) return GroupResult.FAILED.name
        return blocking(GroupResult.FAILED) { client.forgetDevice(uid, sessionId, deviceId) }.name
    }

    override fun replaceKey(sessionId: String?): String {
        val uid = Binder.getCallingUid()
        if (sessionId == null) return GroupResult.REFUSED.name
        return blocking(GroupResult.FAILED) { client.replaceKey(uid, sessionId) }.name
    }

    override fun useCloud(sessionId: String?, isOn: Boolean): String {
        val uid = Binder.getCallingUid()
        if (sessionId == null) return GroupResult.REFUSED.name
        return blocking(GroupResult.FAILED) { client.useCloud(uid, sessionId, isOn) }.name
    }

    override fun connectDevice(sessionId: String?, deviceId: String?, address: String?): String {
        val uid = Binder.getCallingUid()
        if (sessionId == null) return ConnectResult.REFUSED.name
        if (deviceId == null || address == null) return ConnectResult.FAILED.name
        return blocking(ConnectResult.FAILED) { client.connectDevice(uid, sessionId, deviceId, address) }.name
    }

    private fun pair(sessionId: String?, command: PairingCommand): Boolean {
        val uid = Binder.getCallingUid()
        if (sessionId == null) return false
        return blocking(false) { client.pair(uid, sessionId, command) }
    }

    private fun edit(sessionId: String?, edit: AlarmEdit?): String {
        val uid = Binder.getCallingUid()
        if (sessionId == null) return EditResult.SESSION_ENDED.name
        if (edit == null) return EditResult.INVALID.name
        return blocking(EditResult.FAILED) { client.edit(uid, sessionId, edit) }.name
    }
}

/** The receiver gets its own descriptor. The one of this process closes with the object. */
private fun shared(bytes: ByteArray): SharedMemory {
    val memory = SharedMemory.create("diary", bytes.size)
    val buffer = memory.mapReadWrite()
    buffer.put(bytes)
    SharedMemory.unmap(buffer)
    memory.setProtect(OsConstants.PROT_READ)
    return memory
}

private fun <T> blocking(failure: T, call: suspend () -> T): T = try {
    runBlocking { withTimeoutOrNull(CALL_LIMIT_MS) { call() } } ?: failure
} catch (_: StorageException) {
    failure
}

/** An exception of a one-way call has no receiver; the call is simply not executed. */
private inline fun ignoringForeign(call: () -> Unit) = try {
    call()
} catch (_: ForeignCallerException) {
    Unit
}
