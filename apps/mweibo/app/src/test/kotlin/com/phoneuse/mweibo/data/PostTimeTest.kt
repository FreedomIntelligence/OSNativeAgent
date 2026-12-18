package com.phoneuse.mweibo.data

import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test

class PostTimeTest {
    @Test fun epochMillisecondsRespectPhoneTimeZone() {
        assertEquals("01-01 08:00", formatPostTime("1", TimeZone.getTimeZone("Asia/Shanghai")))
        assertEquals("12-31 16:00", formatPostTime("1", TimeZone.getTimeZone("America/Los_Angeles")))
    }
    @Test fun importedLabelsAndMissingTimesRemainDistinct() {
        assertEquals("昨天 18:20", formatPostTime("昨天 18:20"))
        assertEquals("时间未知", formatPostTime(""))
        assertEquals("时间未知", formatPostTime("0"))
    }
}
