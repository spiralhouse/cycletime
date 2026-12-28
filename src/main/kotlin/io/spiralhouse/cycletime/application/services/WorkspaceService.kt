package io.spiralhouse.cycletime.application.services

import io.spiralhouse.cycletime.application.context.McpSession
import io.spiralhouse.cycletime.application.context.currentCaller
import io.spiralhouse.cycletime.application.context.currentWorkspace
import io.spiralhouse.cycletime.application.exceptions.ValidationException
import io.spiralhouse.cycletime.domain.entities.Project
import io.spiralhouse.cycletime.domain.repositories.AgentStateRepository
import io.spiralhouse.cycletime.domain.repositories.ProjectRepository
import io.spiralhouse.cycletime.domain.repositories.UnitOfWork
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.domain.valueobjects.ProjectId
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration

/**
 * Decides which project a request is about, from what the caller named or else from the
 * folder it works in.
 */
class WorkspaceService(
    private val projectRepository: ProjectRepository,
    private val agentState: AgentStateRepository,
    private val unitOfWork: UnitOfWork,
    private val timeProvider: TimeProvider
) {
    /**
     * Notes that the calling session is still around, which keeps its claims alive, and which
     * program it works with, for teammates it stands in the way of.
     */
    suspend fun touch() {
        val caller = currentCaller()
        val program = coroutineContext[McpSession]?.program
        graphLock.withLock {
            unitOfWork.execute {
                if (agentState.recordActivity(caller, timeProvider.now(), program)) agentState.forgetSurplus(caller)
            }
        }
    }

    /** Forgets the sessions of the caller's own that were silent for [age] and hold no task. */
    suspend fun forgetSilentSessions(age: Duration): Int = graphLock.withLock {
        unitOfWork.execute { agentState.forgetSilent(timeProvider.now() - age) }
    }

    /** Links the current folder to the project; false when the request names no folder. */
    suspend fun bind(projectId: ProjectId): Boolean {
        val path = folder() ?: return false
        if (path.length > MAX_PATH_LENGTH) {
            throw ValidationException("The folder path is longer than $MAX_PATH_LENGTH characters")
        }
        graphLock.withLock { unitOfWork.execute { agentState.bindWorkspace(path, projectId, timeProvider.now()) } }
        return true
    }

    /** The live project that the current folder, or the nearest linked folder above it, belongs to. */
    suspend fun boundProject(): Project? {
        val folder = folder() ?: return null
        // The block can run again, so it keeps everything it changes to itself
        return unitOfWork.execute {
            var path: String = folder
            var linked: ProjectId? = null
            while (linked == null && path.isNotEmpty()) {
                linked = agentState.projectForWorkspace(path)
                path = path.substringBeforeLast('/', "")
            }
            linked?.let { projectRepository.findById(it) }
        }
    }

    /**
     * The project named by [ref] (key, id or name), else the folder's project. Only a request
     * that names no folder at all may fall back to the only project there is.
     */
    suspend fun resolve(ref: String?): Project {
        if (ref.isNullOrBlank()) return boundProject() ?: withoutLink()
        return find(ref) ?: throw ValidationException("No project '$ref'. Projects: ${describeAll()}")
    }

    private suspend fun folder(): String? = currentWorkspace()?.trimEnd('/')?.takeIf { it.isNotEmpty() }

    /** A live project by id, key or name. */
    suspend fun find(ref: String): Project? = unitOfWork.execute {
        val value = ref.trim()
        if (runCatching { UUID.fromString(value) }.isSuccess) {
            projectRepository.findById(ProjectId(value))
        } else {
            val all = projectRepository.findAll()
            all.firstOrNull { it.key.equals(value, ignoreCase = true) }
                ?: all.singleOrNull { it.name.equals(value, ignoreCase = true) }
        }
    }

    private suspend fun withoutLink(): Project {
        val all = unitOfWork.execute { projectRepository.findAll() }
        if (all.isEmpty()) {
            throw ValidationException("No project yet. Create one with project_create_project")
        }
        if (folder() == null) {
            return all.singleOrNull()
                ?: throw ValidationException("There are several projects. Pass project: ${describeAll()}")
        }
        throw ValidationException(
            "This folder is not linked to a project. Link it with project_link_folder, create one for it " +
                "with project_create_project, or pass project. Projects: ${describeAll()}"
        )
    }

    private suspend fun describeAll(): String {
        val all = unitOfWork.execute { projectRepository.findAll() }
        if (all.isEmpty()) return "none yet"
        val named = all.sortedBy { it.key ?: it.name }.take(MAX_NAMED)
            .joinToString(", ") { "${it.key ?: it.id.value} (${it.name})" }
        return if (all.size > MAX_NAMED) "$named and ${all.size - MAX_NAMED} more (project_list_projects)" else named
    }

    private companion object {
        const val MAX_PATH_LENGTH = 1000
        const val MAX_NAMED = 20
    }
}
