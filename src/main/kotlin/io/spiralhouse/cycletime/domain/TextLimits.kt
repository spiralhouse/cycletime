package io.spiralhouse.cycletime.domain

import io.spiralhouse.cycletime.domain.exceptions.ValidationException

/**
 * How long what people write may be, whichever way it comes in. Only what is being written is
 * checked: a longer text that is stored already stays readable, and saving around it works.
 */
object TextLimits {
    /** What GitHub allows for an issue's text. Of issues, projects and workflows. */
    const val DESCRIPTION = 65_536

    /** Why a task is blocked or a rule overridden. It is shown in lists and added to descriptions. */
    const val REASON = 2_000

    /** Labels on one task. */
    const val LABELS = 50

    /** Characters as GitHub counts them: a sign outside the basic plane is one, not two. */
    fun checkDescription(what: String, text: String?) = text?.let {
        check("$what description", it.codePointCount(0, it.length), DESCRIPTION)
    }

    fun checkReason(reason: String) = check("A reason", reason.codePointCount(0, reason.length), REASON)

    fun checkLabels(count: Int) {
        if (count > LABELS) {
            throw ValidationException("An issue cannot have more than $LABELS labels: it has $count. Nothing was changed.")
        }
    }

    private fun check(what: String, length: Int, limit: Int) {
        if (length > limit) {
            throw ValidationException(
                "$what cannot exceed $limit characters: it has $length. Nothing was changed."
            )
        }
    }
}
