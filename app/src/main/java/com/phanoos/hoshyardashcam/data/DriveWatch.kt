package com.phanoos.hoshyardashcam.data

/** Says when to warn of the speed or to take a break. Fed with the phone's GPS while driving; times in ms of a clock that never jumps. */
class DriveWatch {
    enum class Alert { SPEED, BREAK }

    private var last = 0L
    private var lastMoving = 0L
    private var driven = 0L
    private var nextBreak = 0L
    private var lastSpeedAlert: Long? = null

    /** [limit] in km/h and [breakHours]: 0 = off. */
    fun feed(now: Long, kmh: Float, limit: Int, breakHours: Int): Set<Alert> {
        val alerts = HashSet<Alert>()

        if (limit <= 0 || kmh <= limit) lastSpeedAlert = null
        // GPS is not exact: a little above the limit is no reason to beep.
        else if (kmh > limit + TOLERANCE && lastSpeedAlert.let { it == null || now - it >= REPEAT_MS }) {
            lastSpeedAlert = now
            alerts += Alert.SPEED
        }

        if (now - lastMoving >= REST_MS) {
            driven = 0
            nextBreak = 0
        }
        if (kmh >= MOVING) {
            // Without GPS for a while (a tunnel, the app closed) it is not known whether the car was moving.
            if (last > 0 && now - last <= GAP_MS) driven += now - last
            lastMoving = now
        }
        last = now
        val due = maxOf(breakHours * 3_600_000L, nextBreak)
        if (breakHours > 0 && driven >= due) {
            nextBreak = driven + REST_MS
            alerts += Alert.BREAK
        }
        return alerts
    }

    private companion object {
        const val TOLERANCE = 3
        const val MOVING = 8f
        const val REPEAT_MS = 20_000L
        const val GAP_MS = 60_000L
        const val REST_MS = 15 * 60_000L
    }
}