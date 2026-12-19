package org.aossie.ogh

import com.ogh.shared.domain.DestinationConnectionStatus

/**
 * Delivers per-output connection status to the session that is currently
 * publishing, and only to it.
 *
 * Output indexes are reused by every session, and so are destination IDs when
 * the same destinations stay enabled. A status callback delivered late by a
 * previous pipeline (for example an output that was still connecting when Stop
 * was pressed) would otherwise reach the new session's listener and change the
 * status shown for the same destination. A listener is therefore bound to the
 * [OutputSessionTracker.Pipeline] that is current when the session starts, and
 * only receives reports from that pipeline.
 *
 * Reports are delivered under this router's lock, so once [bind] or [clear]
 * returns no earlier report is still being delivered. Listeners must not call
 * back into the service or this router.
 */
internal class DestinationStatusRouter {

    private val lock = Any()
    private var boundPipeline: OutputSessionTracker.Pipeline? = null
    private var listener: ((Int, DestinationConnectionStatus) -> Unit)? = null

    /**
     * Binds [listener] to [pipeline], replacing any earlier listener. A null
     * [pipeline] (no session is publishing) binds nothing.
     */
    fun bind(
        pipeline: OutputSessionTracker.Pipeline?,
        listener: (index: Int, status: DestinationConnectionStatus) -> Unit,
    ) {
        synchronized(lock) {
            boundPipeline = pipeline
            this.listener = listener.takeIf { pipeline != null }
        }
    }

    /** Stops delivering reports, for example when the session ends. */
    fun clear() {
        synchronized(lock) {
            boundPipeline = null
            listener = null
        }
    }

    /** Delivers [status] for output [index] only if [pipeline] is the one the listener is bound to. */
    fun report(pipeline: OutputSessionTracker.Pipeline, index: Int, status: DestinationConnectionStatus) {
        synchronized(lock) {
            if (pipeline === boundPipeline) listener?.invoke(index, status)
        }
    }
}
