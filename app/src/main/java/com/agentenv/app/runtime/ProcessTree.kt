package com.agentenv.app.runtime

import java.io.File

/**
 * Killing only the direct child (bash) leaves grandchildren behind:
 * the CLI, node, and any tool the agent spawned keep running, hold
 * the stdout pipe, burn battery, and can write files after the user
 * tapped Stop. Android has no ProcessHandle on older releases, so
 * descendants are found by scanning /proc parent ids.
 *
 * The descendant list must be collected BEFORE the parent dies —
 * afterwards children are reparented to init and the trail is lost.
 */
object ProcessTree {

    private fun pidOf(process: Process): Int? {
        // Android's Process has no public pid(); the implementation
        // keeps it in a private field. This app targets SDK 28, so
        // hidden-API reflection restrictions do not block the read.
        // If it ever fails, killTree still destroys the direct child.
        return runCatching {
            val field = process.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            (field.get(process) as Number).toInt()
        }.getOrNull()
    }

    /** All descendant pids of [rootPid], deepest first. */
    private fun descendantsOf(rootPid: Int): List<Int> {
        val childrenByParent = HashMap<Int, MutableList<Int>>()
        val procDir = File("/proc")
        val entries = runCatching { procDir.listFiles() }.getOrNull() ?: return emptyList()
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            // /proc/<pid>/stat: pid (comm) state ppid ... — comm may
            // contain spaces/parens, so parse after the last ')'.
            val stat = runCatching { File(entry, "stat").readText() }.getOrNull() ?: continue
            val close = stat.lastIndexOf(')')
            if (close < 0 || close + 2 >= stat.length) continue
            val fields = stat.substring(close + 2).split(' ')
            // fields[0] = state, fields[1] = ppid
            val ppid = fields.getOrNull(1)?.toIntOrNull() ?: continue
            childrenByParent.getOrPut(ppid) { ArrayList() }.add(pid)
        }
        val ordered = ArrayList<Int>()
        val stack = ArrayList<Int>()
        stack.add(rootPid)
        while (stack.isNotEmpty()) {
            val current = stack.removeAt(stack.lastIndex)
            for (child in childrenByParent[current].orEmpty()) {
                ordered.add(child)
                stack.add(child)
            }
        }
        // Deepest last-found first so leaves die before their parents
        // can respawn or reparent them.
        return ordered.reversed()
    }

    private fun signal(pid: Int, sig: Int) {
        runCatching { android.os.Process.sendSignal(pid, sig) }
    }

    private fun alive(pid: Int): Boolean = File("/proc/$pid").exists()

    /**
     * SIGTERM the whole tree (descendants first, then the process),
     * wait briefly, then SIGKILL whatever is still alive. Blocks the
     * calling thread for at most ~500 ms — call from a worker thread.
     */
    fun killTree(process: Process) {
        val rootPid = pidOf(process)
        val descendants = if (rootPid != null) descendantsOf(rootPid) else emptyList()
        for (pid in descendants) signal(pid, SIGTERM)
        runCatching { process.destroy() }
        if (descendants.isEmpty() && !process.isAlive) {
            // Direct child already gone; a reparented grandchild may
            // still hold stdout, so closing our end is the only thing
            // that unblocks the reader.
            runCatching { process.inputStream.close() }
            return
        }
        Thread.sleep(400)
        for (pid in descendants) if (alive(pid)) signal(pid, SIGKILL)
        if (process.isAlive) runCatching { process.destroyForcibly() }
        // Unblock readLine() even if something still holds the pipe.
        runCatching { process.inputStream.close() }
    }

    private const val SIGTERM = 15
    private const val SIGKILL = 9
}
