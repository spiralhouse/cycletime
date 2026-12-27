package io.spiralhouse.cycletime.application.services

import io.spiralhouse.cycletime.domain.entities.Issue
import io.spiralhouse.cycletime.domain.services.TaskGraph
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId

/** The task graph together with what is needed to name its issues. */
class Board(val graph: TaskGraph, private val prefixes: Map<ProjectId, String>) {
    /** The issue's key, such as ACME-12, or its id when it has no project. */
    fun key(issue: Issue): String {
        val prefix = issue.projectId?.let { prefixes[it] }
        return if (prefix != null && issue.number != null) "$prefix-${issue.number}" else issue.id.value
    }

    fun keys(issues: Collection<Issue>): List<String> = issues.map { key(it) }
}
