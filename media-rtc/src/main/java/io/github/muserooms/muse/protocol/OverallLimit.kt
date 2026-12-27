package io.github.muserooms.muse.protocol

/**
 * How long a call may run past its overall limit while Muse is still speaking or working, so a
 * long reply ends before the call does. Past this the call ends even mid-reply.
 */
const val OVERALL_GRACE_MS = 120_000L

/**
 * Whether a call that has run [elapsedMs] should end at its overall limit [overallMs]. At the
 * limit it waits while [busy] (Muse speaking, working, or the user talking), up to [OVERALL_GRACE_MS].
 */
fun overallDue(elapsedMs: Long, overallMs: Long, busy: Boolean): Boolean =
    elapsedMs >= overallMs && (!busy || elapsedMs - overallMs >= OVERALL_GRACE_MS)
