package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.personalization.AnalyticsEvent
import win.milmanart.xmusic.personalization.Telemetry
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Single-owner registry for the process-wide [Telemetry] writer. Each installation receives a distinct token.
 * Only the identical token can uninstall the current writer; an older owner's close can never detach a successor.
 * Admission (current-owner check) happens under one short monitor, while the wrapped writer itself is invoked
 * without holding that monitor, so SQL/draining never runs under the owner lock. Retirement waits for already
 * admitted writer calls to return before reporting completion, so no new event can be accepted after it.
 */
internal object DesktopTelemetryOwner {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    private class Owner(val token: Any, val writer: (AnalyticsEvent) -> Unit) {
        var retired = false
        var inFlight = 0
    }

    private var current: Owner? = null

    fun install(config: Telemetry.Config): Any {
        val token = Any()
        lock.withLock {
            val owner = Owner(token, config.writer)
            current = owner
            val wrapped = config.copy(
                writer = { event ->
                    var admitted = false
                    lock.withLock {
                        val active = current
                        if (active === owner && !active.retired) {
                            active.inFlight++
                            admitted = true
                        }
                    }
                    if (admitted) {
                        try {
                            owner.writer(event)
                        } finally {
                            lock.withLock {
                                owner.inFlight--
                                if (owner.inFlight == 0) changed.signalAll()
                            }
                        }
                    }
                },
            )
            Telemetry.install(wrapped)
        }
        return token
    }

    fun uninstall(token: Any) {
        var retired: Owner? = null
        lock.withLock {
            val active = current ?: return
            if (active.token !== token) return
            active.retired = true
            current = null
            Telemetry.uninstall()
            retired = active
        }
        val owner = retired ?: return
        lock.withLock {
            while (owner.inFlight > 0) {
                try {
                    changed.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }
}
