package todo.application.port.in

import todo.domain.*

/** Inbound port for syncing codebase `// TODO(...)` comments into live todos and detecting overdue debt. */
trait CodebaseSyncService[F[_]]:

  def sync(comments: List[SourceTodoComment]): Result[F, CodebaseSyncReport]
