package dev.codeassist.python.build


import dev.ide.build.Task
import dev.ide.build.TaskGraph

/**
 * Represents a sequential task graph for Python Run actions.
 *
 * Each task depends on the preceding task, and every task
 * occupies its own topological level.
 */
internal class PythonTaskGraph(
    override val tasks: List<Task>
) : TaskGraph {

    override fun dependencies(task: Task): List<Task> {
        val index = tasks.indexOf(task)

        return if (index > 0) {
            listOf(tasks[index - 1])
        } else {
            emptyList()
        }
    }

    override fun topologicalLevels(): List<List<Task>> =
        tasks.map { task -> listOf(task) }
}
