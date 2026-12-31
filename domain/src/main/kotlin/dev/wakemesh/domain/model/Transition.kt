package dev.wakemesh.domain.model

/** FAILED is temporary and is not stored in the Inbox: the same message may be applied later. */
enum class ResultCode { APPLIED, DUPLICATE, STALE, REJECTED, FAILED }

/** The first three are WM/1 reasons; the rest are domain details that the protocol maps to them. */
enum class Reason {
    FORBIDDEN,
    WRONG_EPOCH,
    INVALID_STATE,

    /** The action came noticeably before the start of the occurrence. */
    CLOCK_SKEW,
    UNKNOWN_PLAN,
    INVALID_PLAN,
    REVISION_CONFLICT,
    SNOOZE_LIMIT,
    SKIP_LIMIT,
    OUT_OF_WINDOW,
    NOT_DUE,
    OUTDATED,
}

/** Outcome of one input. For DUPLICATE [original] is the stored result code of the first copy. */
data class Reply(val code: ResultCode, val reason: Reason? = null, val original: ResultCode? = null)

/** New state plus the effects to run after it is committed, in the given order. */
data class Transition(val state: State, val effects: List<Effect>, val reply: Reply)
