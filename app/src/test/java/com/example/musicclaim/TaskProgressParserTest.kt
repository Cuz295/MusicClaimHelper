package com.example.musicclaim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TaskProgressParserTest {
    @Test
    fun parsesDifferentOcrFormats() {
        assertEquals(2, TaskProgressParser.parse("点击跳转第三方应用浏览5秒得好礼(2/5)"))
        assertEquals(3, TaskProgressParser.parse("任务进度 （３／５）"))
        assertEquals(4, TaskProgressParser.parse("任务 4 / 5"))
    }

    @Test
    fun ignoresUnrelatedText() {
        assertNull(TaskProgressParser.parse("浏览5秒得好礼"))
        assertNull(TaskProgressParser.parse("第7天"))
    }
}
