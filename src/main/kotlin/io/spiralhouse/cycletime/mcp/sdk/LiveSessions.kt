package io.spiralhouse.cycletime.mcp.sdk

private const val REMEMBERED_ENDED = 10_000

/**
 * Who holds which MCP session on a shared server. Nobody is refused for holding too many: the
 * session idle longest is ended instead, the caller's own when they are over their share, and
 * that of whoever holds most when the server is full.
 */
class LiveSessions(private val perCaller: Int, private val total: Int) {
    /** Each caller's sessions, the one idle longest first. */
    private val held = HashMap<String, LinkedHashSet<String>>()
    private val owners = HashMap<String, String>()
    private val programs = HashMap<String, String>()
    /** Ended sessions and whose they were. */
    private val ended = LinkedHashMap<String, String>()

    /** Notes that [caller] has just used [session] and returns the sessions to end for it. */
    @Synchronized
    fun used(caller: String, session: String): List<String> {
        if (owners.getOrPut(session) { caller } != caller) return emptyList()
        val own = held.getOrPut(caller) { LinkedHashSet() }
        own.remove(session)
        own.add(session)
        val over = mutableListOf<String>()
        while (own.size > perCaller) over += end(caller)
        while (owners.size > total) over += end(held.maxBy { it.value.size }.key)
        return over
    }

    /** Ends all of [caller]'s sessions and returns them. */
    @Synchronized
    fun endAll(caller: String): List<String> = List(held[caller]?.size ?: 0) { end(caller) }

    @Synchronized
    fun ownerOfEnded(session: String): String? = ended[session]

    /** Remembers what [caller]'s program calls itself, for as long as their [session] lives. */
    @Synchronized
    fun introduce(caller: String, session: String, program: String) {
        if (owners[session] == caller) programs[session] = program
    }

    @Synchronized
    fun program(session: String?): String? = programs[session]

    @Synchronized
    fun hasEnded(session: String): Boolean = session in ended

    private fun end(caller: String): String {
        val own = held.getValue(caller)
        val session = own.first()
        own.remove(session)
        if (own.isEmpty()) held.remove(caller)
        owners.remove(session)
        programs.remove(session)
        ended[session] = caller
        if (ended.size > REMEMBERED_ENDED) ended.remove(ended.keys.first())
        return session
    }
}
