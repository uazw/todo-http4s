-- Add task duration estimates and a directed acyclic dependency table between todos.
ALTER TABLE todos
    ADD COLUMN estimate_minutes INTEGER CHECK (estimate_minutes IS NULL OR estimate_minutes > 0);

CREATE TABLE todo_dependencies (
    todo_id       UUID NOT NULL REFERENCES todos (id) ON DELETE CASCADE,
    blocked_by_id UUID NOT NULL REFERENCES todos (id) ON DELETE CASCADE,
    PRIMARY KEY (todo_id, blocked_by_id),
    CHECK (todo_id <> blocked_by_id)
);

CREATE INDEX todo_dependencies_blocked_by_idx ON todo_dependencies (blocked_by_id);
