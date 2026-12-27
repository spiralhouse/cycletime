package io.spiralhouse.cycletime.infrastructure.database

/**
 * The schema as it was before migrations existed (commit 535895e), frozen as SQL.
 * On a database made back then every statement is a no-op, so its rows are untouched.
 */
val BaselineMigration = Migration(1, "baseline schema") {
    BASELINE.split(";").map { it.trim() }.filter { it.isNotEmpty() }.forEach { exec(it) }
}

private const val BASELINE = """
CREATE TABLE IF NOT EXISTS projects (
    id VARCHAR(100) PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    description TEXT,
    status VARCHAR(50) DEFAULT 'active' NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    deleted_at TIMESTAMP
);
CREATE INDEX IF NOT EXISTS projects_deleted_at_id ON projects (deleted_at, id);

CREATE TABLE IF NOT EXISTS workflows (
    id VARCHAR(100) PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    description TEXT,
    initial_status VARCHAR(50) NOT NULL,
    allowed_statuses TEXT NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    deleted_at TIMESTAMP
);
CREATE INDEX IF NOT EXISTS workflows_name ON workflows (name);
CREATE INDEX IF NOT EXISTS workflows_initial_status ON workflows (initial_status);
CREATE INDEX IF NOT EXISTS workflows_deleted_at_id ON workflows (deleted_at, id);

CREATE TABLE IF NOT EXISTS audit_logs (
    id VARCHAR(100) PRIMARY KEY,
    entity_type VARCHAR(50) NOT NULL,
    entity_id VARCHAR(100) NOT NULL,
    operation VARCHAR(50) NOT NULL,
    purged_by VARCHAR(100) NOT NULL,
    "timestamp" TIMESTAMP NOT NULL,
    metadata TEXT
);
CREATE INDEX IF NOT EXISTS audit_logs_entity_id ON audit_logs (entity_id);
CREATE INDEX IF NOT EXISTS audit_logs_entity_type ON audit_logs (entity_type);
CREATE INDEX IF NOT EXISTS audit_logs_timestamp ON audit_logs ("timestamp");

CREATE TABLE IF NOT EXISTS issues (
    id VARCHAR(100) PRIMARY KEY,
    project_id VARCHAR(100),
    parent_id VARCHAR(100),
    title VARCHAR(255) NOT NULL,
    description TEXT,
    issue_type VARCHAR(20) NOT NULL,
    status VARCHAR(50) DEFAULT 'todo' NOT NULL,
    priority INT DEFAULT 0 NOT NULL,
    estimate INT,
    assignee_id VARCHAR(100),
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    deleted_at TIMESTAMP,
    CONSTRAINT fk_issues_project_id__id FOREIGN KEY (project_id)
        REFERENCES projects (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_issues_parent_id__id FOREIGN KEY (parent_id)
        REFERENCES issues (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE INDEX IF NOT EXISTS issues_project_id ON issues (project_id);
CREATE INDEX IF NOT EXISTS issues_parent_id ON issues (parent_id);
CREATE INDEX IF NOT EXISTS issues_status ON issues (status);
CREATE INDEX IF NOT EXISTS issues_assignee_id ON issues (assignee_id);
CREATE INDEX IF NOT EXISTS issues_project_id_issue_type_status ON issues (project_id, issue_type, status);
CREATE INDEX IF NOT EXISTS issues_deleted_at_parent_id ON issues (deleted_at, parent_id);

CREATE TABLE IF NOT EXISTS session_states (
    id VARCHAR(100) PRIMARY KEY,
    session_key VARCHAR(100) NOT NULL,
    project_id VARCHAR(100),
    current_context TEXT,
    last_activity TIMESTAMP NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL,
    CONSTRAINT session_states_session_key_unique UNIQUE (session_key),
    CONSTRAINT fk_session_states_project_id__id FOREIGN KEY (project_id)
        REFERENCES projects (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE INDEX IF NOT EXISTS session_states_last_activity ON session_states (last_activity);
CREATE INDEX IF NOT EXISTS session_states_project_id ON session_states (project_id);

CREATE TABLE IF NOT EXISTS issue_dependencies (
    id VARCHAR(100) PRIMARY KEY,
    blocker_id VARCHAR(100) NOT NULL,
    blocked_id VARCHAR(100) NOT NULL,
    dependency_type VARCHAR(20) DEFAULT 'blocks' NOT NULL,
    created_at TIMESTAMP NOT NULL,
    CONSTRAINT issue_dependencies_blocker_id_blocked_id_unique UNIQUE (blocker_id, blocked_id),
    CONSTRAINT fk_issue_dependencies_blocker_id__id FOREIGN KEY (blocker_id)
        REFERENCES issues (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_issue_dependencies_blocked_id__id FOREIGN KEY (blocked_id)
        REFERENCES issues (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE INDEX IF NOT EXISTS issue_dependencies_blocker_id ON issue_dependencies (blocker_id);
CREATE INDEX IF NOT EXISTS issue_dependencies_blocked_id ON issue_dependencies (blocked_id);

CREATE TABLE IF NOT EXISTS issue_labels (
    issue_id VARCHAR(100) NOT NULL,
    label VARCHAR(100) NOT NULL,
    CONSTRAINT pk_issue_labels PRIMARY KEY (issue_id, label),
    CONSTRAINT fk_issue_labels_issue_id__id FOREIGN KEY (issue_id)
        REFERENCES issues (id) ON DELETE RESTRICT ON UPDATE RESTRICT
);
CREATE INDEX IF NOT EXISTS issue_labels_issue_id ON issue_labels (issue_id);
CREATE INDEX IF NOT EXISTS issue_labels_label ON issue_labels (label)
"""
