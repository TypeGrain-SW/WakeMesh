package dev.wakemesh.simulator.check

/**
 * Confirmed defects of the domain that random nights hit. The rule is still checked and every hit
 * is traced and counted, but it does not fail the suite. `KnownDefectScenarios` keeps a minimal
 * reproduction of each one. Remove an entry when the domain is fixed.
 */
enum class KnownDefect {
    /** Any edit less than 5 s before T cancels the date on all nodes, also when the new time is later today. */
    EDIT_JUST_BEFORE_START,

    /** An edit after T on the author's clock cancels the date on a node whose clock has not reached T. */
    EDIT_AFTER_START,

    /**
     * A lost cancellation of a Skip that arrives with a repeated plan after T changes nothing: the
     * node stays silent although its own ring or the next round is still ahead.
     */
    LATE_UNSKIP,

    /**
     * One edit takes today's date out of the plan, a later one brings it back. A node that had
     * removed the date has refused a Stop or Snooze of the earlier ring for good, so the new time
     * rings there, while other nodes keep the date as finished.
     */
    DATE_PLANNED_AGAIN,
}
