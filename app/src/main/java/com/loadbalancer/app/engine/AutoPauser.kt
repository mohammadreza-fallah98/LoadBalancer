package com.loadbalancer.app.engine

/**
 * With fewer than two working networks there is nothing to merge, so merging pauses and resumes once
 * a second one works. Switching cuts open connections, so both directions wait for things to settle.
 */
class AutoPauser(private val clock: () -> Long = System::currentTimeMillis) {
    enum class Action { NONE, PAUSE, RESUME }

    var enabled = false
    private var waiting = false
    private var held = false
    private var since: Long? = null
    private var lastSwitch: Long? = null

    /** The user switched merging on; with a single network it stays on until a second one has been seen. */
    fun userStarted(usable: Int) {
        waiting = false
        held = usable < 2
        since = null
    }

    fun tick(merging: Boolean, usable: Int, busy: Boolean): Action {
        if (!enabled) {
            since = null
            if (merging || !waiting) return Action.NONE
            waiting = false
            return Action.RESUME
        }
        if (usable >= 2) held = false
        val wanted = if (merging) usable < 2 && !held else waiting && usable >= 2
        if (!wanted) {
            since = null
            return Action.NONE
        }
        val now = clock()
        val start = since ?: now.also { since = it }
        val delay = when {
            !merging -> RESUME_AFTER
            busy -> PAUSE_AFTER_BUSY
            else -> PAUSE_AFTER_IDLE
        }
        if (now - start < delay || lastSwitch?.let { now - it < MIN_GAP } == true) return Action.NONE
        since = null
        lastSwitch = now
        waiting = merging
        return if (merging) Action.PAUSE else Action.RESUME
    }

    companion object {
        const val PAUSE_AFTER_IDLE = 10_000L
        const val PAUSE_AFTER_BUSY = 120_000L
        const val RESUME_AFTER = 3_000L
        const val MIN_GAP = 30_000L
    }
}
