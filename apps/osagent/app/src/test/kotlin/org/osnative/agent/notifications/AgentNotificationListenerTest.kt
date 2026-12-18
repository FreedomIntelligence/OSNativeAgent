package org.osnative.agent.notifications

import android.app.Notification
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentNotificationListenerTest {
    @Test
    fun `synthetic auto-group summaries stay outside the agent event surface`() {
        assertFalse(
            AgentNotificationListener.shouldExposeNotification(
                Notification.FLAG_GROUP_SUMMARY or AgentNotificationListener.FLAG_AUTOGROUP_SUMMARY,
            ),
        )
    }

    @Test
    fun `ordinary and app-authored summary notifications remain visible`() {
        assertTrue(AgentNotificationListener.shouldExposeNotification(Notification.FLAG_AUTO_CANCEL))
        assertTrue(AgentNotificationListener.shouldExposeNotification(Notification.FLAG_GROUP_SUMMARY))
    }
}
