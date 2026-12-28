package io.spiralhouse.cycletime.domain.exceptions

open class DomainException(message: String, cause: Throwable? = null) : Exception(message, cause)

class InvalidSessionKeyException(key: String) : DomainException("Invalid session key format: $key")

class ProjectNotFoundException(id: String) : DomainException("Project not found: $id")

class IssueNotFoundException(id: String) : DomainException("Issue not found: $id")

class WorkflowNotFoundException(id: String) : DomainException("Workflow not found: $id")

class SessionNotFoundException(key: String) : DomainException("Session not found: $key")

class InvalidStateTransitionException(from: String, to: String) :
    DomainException("Invalid state transition from $from to $to")

class DependencyCycleException(message: String) : DomainException(message)

class ValidationException(message: String) : DomainException(message)

class ParentIssueDeletedException(message: String) : DomainException(message)

/** A request refused because of the current state. Its message is written for the caller. */
class RefusedException(message: String) : IllegalStateException(message)
