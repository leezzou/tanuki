package com.tanuki.relay

import org.junit.Assert.*
import org.junit.Test

class DesktopPublicMarkTest {
    @Test fun sameNameDistinctLabelsAndStableIdentity() {
        val first = "desktop:8bca207d" + "1".repeat(56)
        val second = "desktop:75cf8e99" + "2".repeat(56)
        val a = PairedComputer(first,"工作电脑","DSH Go · 同一 Wi-Fi",false,true)
        val b = PairedComputer(second,"工作电脑","DSH Go · 同一 Wi-Fi",false,true)
        assertEquals("DSH Go · 8bca207d",a.summary)
        assertEquals("工作电脑 · 75cf8e99",b.label)
        assertNotEquals(a.summary,b.summary)
        assertNotEquals(a.label,b.label)
        assertEquals(first,a.id)
        assertEquals(second,b.id)
        assertEquals(desktopPublicMark(first),a.label.substringAfterLast(" · "))
        assertEquals(desktopPublicMark(second),b.summary.substringAfterLast(" · "))
    }

    @Test fun invalidAndNonDesktopIdsNeverReachDisplay() {
        val valid = "desktop:" + "ab".repeat(32)
        for (other in listOf("",valid + "0",valid.dropLast(1),valid + "\n",
            valid.replace("ab","xy"),valid.substringAfter(':'),"relay:$valid")) {
            assertNull(desktopPublicMark(other))
            val row = PairedComputer(other,"电脑","DSH Go · 同一 Wi-Fi",false,true)
            assertEquals("电脑",row.label)
            assertEquals("DSH Go · 同一 Wi-Fi",row.summary)
        }
        val remote = PairedComputer(valid,"电脑","中继",false,false)
        assertEquals("电脑",remote.label)
        assertEquals("中继",remote.summary)
        assertEquals("授权已过期，请重新扫码",PairedComputer(valid,"电脑","中继",true,false).summary)
    }
}
