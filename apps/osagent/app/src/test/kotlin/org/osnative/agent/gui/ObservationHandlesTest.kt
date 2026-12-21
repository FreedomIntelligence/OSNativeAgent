package org.osnative.agent.gui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ObservationHandlesTest {
    private data class Locator(
        val path: String, val text: String, val bounds: List<Int> = listOf(0, 0, 100, 40),
        val selected: Boolean = false, val window: Int = 1, val uniqueId: String = "control",
    )

    private var next = 0
    private val cache = ObservationHandles<Locator> { "node_${++next}" }
    private fun observe(vararg nodes: Locator): List<String> {
        cache.beginSnapshot()
        val handles = nodes.map(cache::handleFor)
        cache.finishSnapshot()
        return handles
    }

    @Test fun identicalFreshSnapshotsReuseHandlesWithoutGrowingTheCache() {
        val nodes = arrayOf(Locator("0", "root"), Locator("0/0", "消息"))
        val first = observe(*nodes)
        repeat(1500) { assertEquals(first, observe(*nodes)) }
        assertEquals(2, next)
    }

    @Test fun bannerChangesDoNotInvalidateUnchangedControls() {
        val button = Locator("0/0", "消息")
        val banner = Locator("0/1", "第一条公告")
        val first = observe(button, banner)
        val changed = observe(button, banner.copy(text = "第二条公告"))
        assertEquals(first[0], changed[0])
        assertNotEquals(first[1], changed[1])
    }

    @Test fun changedPositionStateAndAndroidIdentityReceiveNewHandles() {
        val original = Locator("0", "消息")
        for (changed in listOf(
            original.copy(bounds = listOf(0, 40, 100, 80)), original.copy(selected = true),
            original.copy(window = 2), original.copy(uniqueId = "replacement"),
        )) {
            val before = observe(original).single()
            assertNotEquals(before, observe(changed).single())
        }
    }

    @Test fun returningAfterDisappearanceDoesNotRecycleAnOldHandle() {
        val node = Locator("0", "取消")
        val first = observe(node).single()
        observe()
        assertNotEquals(first, observe(node).single())
    }
}
