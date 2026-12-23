package dev.pocketade

import org.junit.Assert.*
import org.junit.Test

class SessionTreeTest {
    private fun conv(id: String, group: String = "", parent: String = "") = WorkSession(id, "/p", id, "idle", agent = "claude", group = group, parent = parent)
    private fun keys(rows: List<ListRow>) = rows.map { r -> when (r) { is GroupRow -> "[${r.name}]"; is SessionRow -> "  ".repeat(r.depth) + r.session.id } }

    @Test fun groupsThenConversationsThenSubConversations() {
        // Newest first, as the daemon sends them.
        val items = listOf(conv("c2", "알림", "c1"), conv("loose"), conv("c1", "알림"), conv("c3", "알림")).map { it to RunState.None }
        assertEquals(listOf("[알림]", "  c1", "    c2", "  c3", "loose"), keys(sessionRows(items, emptySet())))
    }

    @Test fun urgencyBubblesUpThroughFoldedGroupsAndParents() {
        val items = listOf(conv("new"), conv("child", parent = "old"), conv("old", "g")).map { it to if (it.id == "child") RunState.Waiting else RunState.None }
        val folded = sessionRows(items, setOf(groupKey("g")))
        assertEquals(listOf("[g]", "new"), keys(folded))
        assertEquals(RunState.Waiting, (folded[0] as GroupRow).state)
        assertEquals(2, (folded[0] as GroupRow).count)
        val parent = sessionRows(items, setOf("claude:old")).filterIsInstance<SessionRow>().single { it.session.id == "old" }
        assertTrue(parent.folded); assertEquals(1, parent.children); assertEquals(RunState.Waiting, parent.state)
    }

    @Test fun missingParentsAndLoopsLeaveConversationsVisible() {
        val items = listOf(conv("orphan", parent = "archived"), conv("a", parent = "b"), conv("b", parent = "a"), conv("self", parent = "self")).map { it to RunState.None }
        assertEquals(setOf("orphan", "a", "b", "self"), sessionRows(items, emptySet()).filterIsInstance<SessionRow>().map { it.session.id }.toSet())
    }

    @Test fun searchIsFlatAndSaysWhereEachMatchIsFiled() {
        val items = listOf(conv("child", "g", "root"), conv("root", "g")).map { it to RunState.None }
        val rows = sessionRows(items, setOf(groupKey("g")), flat = true).filterIsInstance<SessionRow>()
        assertEquals(listOf("g › root", "g"), rows.map { it.where })
    }

    @Test fun subtreeHoldsEveryLevelBelow() {
        val all = listOf(conv("a"), conv("b", parent = "a"), conv("c", parent = "b"), conv("d"))
        assertEquals(setOf("a", "b", "c"), subtree(all[0], all))
    }
}
