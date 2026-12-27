package io.spiralhouse.cycletime.application.services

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
    /** Notes that the calling session is still around, which keeps its claims alive. */
    suspend fun touch() {
        val caller = currentCaller()
        graphLock.withLock { unitOfWork.execute { agentState.recordActivity(caller, timeProvider.now()) } }
    }

    /** Links the current folder to the project; does nothing when the request has no folder. */
    suspend fun bind(projectId: ProjectId) {
        val path = currentWorkspace() ?: return
        graphLock.withLock { unitOfWork.execute { agentState.bindWorkspace(path, projectId, timeProvider.now()) } }
    }

    /** The live project the current folder is linked to, if any. */
    suspend fun boundProject(): Project? {
        val path = currentWorkspace() ?: return null
        return unitOfWork.execute {
            agentState.projectForWorkspace(path)?.let { projectRepository.findById(it) }
        }
    }

    /**
     * The project named by [ref] (key, id or name), else the folder's project, else the only one.
     * Naming a project links the folder to it if it has none; [rebind] replaces an existing link.
     */
    suspend fun resolve(ref: String?, rebind: Boolean = false): Project {
        if (ref.isNullOrBlank()) return boundProject() ?: onlyProject()
        val project = find(ref) ?: throw ValidationException("No project '$ref'. Projects: ${describeAll()}")
        if (rebind || boundProject() == null) bind(project.id)
        return project
    }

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

    private suspend fun onlyProject(): Project {
        val all = unitOfWork.execute { projectRepository.findAll() }
        return all.singleOrNull() ?: throw ValidationException(
            if (all.isEmpty()) {
                "No project yet. Create one with project_create_project"
            } else {
                "This folder is not linked to a project and there are several. Pass project: ${describeAll()}"
            }
        )
    }

    private suspend fun describeAll(): String {
        val all = unitOfWork.execute { projectRepository.findAll() }
        if (all.isEmpty()) return "none yet"
        return all.sortedBy { it.key ?: it.name }.joinToString(", ") { "${it.key ?: it.id.value} (${it.name})" }
    }
}
