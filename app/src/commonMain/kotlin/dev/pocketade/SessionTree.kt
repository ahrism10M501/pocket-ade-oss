package dev.pocketade

/** A row of the conversation list: a group header, or a conversation [SessionRow.depth] steps in from the left. */
sealed interface ListRow { val key: String }

/** [state] is the most urgent state inside, so a folded group still shows that something wants the user. */
data class GroupRow(val name: String, val count: Int, val state: RunState, val folded: Boolean) : ListRow {
    override val key get() = groupKey(name)
}

/**
 * [children] counts every conversation filed under this one and [state] is the most urgent of them and itself.
 * [where] names the group and parent of a match when the list is flat.
 */
data class SessionRow(val session: WorkSession, val run: RunState, val depth: Int = 0, val children: Int = 0, val state: RunState = run,
                      val folded: Boolean = false, val where: String = "") : ListRow {
    override val key get() = session.key
}

fun groupKey(name: String) = "group:$name"

/** The parent a conversation shows under: present in [byId], and not part of a loop. */
private fun visibleParent(x: WorkSession, byId: Map<String, WorkSession>): WorkSession? {
    if (x.parent.isEmpty()) return null
    val first = byId[x.parent] ?: return null
    val seen = mutableSetOf(x.key)
    var p: WorkSession? = first
    while (p != null) {
        if (!seen.add(p.key)) return null
        p = if (p.parent.isEmpty()) null else byId[p.parent]
    }
    return first
}

/**
 * Lays out [items] (already filtered, in the daemon's newest-first order) as group → conversation → sub-conversations.
 * A parent missing from [items] (archived, in another folder, deleted) leaves its children at the top level, and a child
 * shows under its parent whatever its own group says. At every level, what wants the user comes first, then what changed
 * last. [flat] puts every match on its own line (search) and says where it is filed.
 */
fun sessionRows(items: List<Pair<WorkSession, RunState>>, folded: Set<String>, flat: Boolean = false): List<ListRow> {
    val byId = items.reversed().associate { it.first.id to it.first }
    val parentOf = items.associate { it.first.key to visibleParent(it.first, byId)?.key }
    if (flat) {
        val byKey = items.associate { it.first.key to it.first }
        return items.sortedBy { it.second.ordinal }.map { (session, run) ->
            val parent = parentOf[session.key]?.let(byKey::get)
            SessionRow(session, run, where = listOfNotNull(session.group.ifEmpty { null }, parent?.title).joinToString(" › "))
        }
    }
    val order = items.withIndex().associate { (i, x) -> x.first.key to i }
    val kids = items.groupBy { parentOf[it.first.key] }

    class Total(val state: RunState, val newest: Int, val count: Int)
    val totals = HashMap<String, Total>()
    fun total(item: Pair<WorkSession, RunState>): Total = totals.getOrPut(item.first.key) {
        val inner = kids[item.first.key].orEmpty().map(::total)
        Total((inner.map { it.state } + item.second).minBy { it.ordinal }, (inner.map { it.newest } + order.getValue(item.first.key)).min(), inner.sumOf { it.count + 1 })
    }
    val urgentFirst = compareBy<Total>({ it.state.ordinal }, { it.newest })

    val rows = mutableListOf<ListRow>()
    fun emit(item: Pair<WorkSession, RunState>, depth: Int) {
        val t = total(item)
        val closed = t.count > 0 && item.first.key in folded
        rows += SessionRow(item.first, item.second, depth, t.count, t.state, closed)
        if (!closed) kids[item.first.key].orEmpty().sortedWith(compareBy(urgentFirst, ::total)).forEach { emit(it, depth + 1) }
    }
    val roots = kids[null].orEmpty().groupBy { it.first.group }
    val groups = roots.filterKeys { it.isNotEmpty() }.map { (name, members) ->
        val inner = members.map(::total)
        val t = Total(inner.minBy { it.state.ordinal }.state, inner.minOf { it.newest }, inner.sumOf { it.count + 1 })
        t to {
            val closed = groupKey(name) in folded
            rows += GroupRow(name, t.count, t.state, closed)
            if (!closed) members.sortedWith(compareBy(urgentFirst, ::total)).forEach { emit(it, 1) }
        }
    }
    val loose = roots[""].orEmpty().map { item -> total(item) to { emit(item, 0) } }
    (groups + loose).sortedWith(compareBy(urgentFirst) { it.first }).forEach { it.second() }
    return rows
}

/** Ids of [of] and every conversation filed under it, so a move cannot put a conversation inside itself. */
fun subtree(of: WorkSession, all: List<WorkSession>): Set<String> {
    val ids = mutableSetOf(of.id)
    do { val before = ids.size; all.forEach { if (it.parent in ids) ids += it.id } } while (ids.size != before)
    return ids
}
