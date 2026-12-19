package com.local.ktv

import org.junit.Assert.*
import org.junit.Test

/** 线上 update.json 更新解析与版本比较的纯逻辑测试。 */
class AppUpdateManagerTest {
    private fun json(
        version: String = "3.1.2",
        apkUrl: String = "https://host/maidong-ktv-3.1.2-arm.apk?sharecode=X",
        apkName: String = "maidong-ktv-3.1.2-arm.apk",
        name: String = "麦动KTV 3.1.2",
        notes: String = "更新说明",
    ) = """{"version":"$version","name":"$name","notes":"$notes","apkName":"$apkName","apkUrl":"$apkUrl"}"""

    @Test fun parseOnlineRelease() {
        val r = AppUpdateManager.parseRelease(json(), "3.1.1")
        assertNotNull(r)
        assertEquals("3.1.2", r!!.version)
        assertEquals("maidong-ktv-3.1.2-arm.apk", r.apkName)
        assertTrue(r.apkUrl.contains("sharecode="))
        assertEquals("更新说明", r.notes)
        assertEquals("麦动KTV 3.1.2", r.title)
    }

    @Test fun noNewerVersionReturnsNull() {
        assertNull(AppUpdateManager.parseRelease(json(version = "3.1.1"), "3.1.1"))
        assertNull(AppUpdateManager.parseRelease(json(version = "3.1.0"), "3.1.1"))
    }

    @Test fun missingApkUrlReturnsNull() {
        assertNull(AppUpdateManager.parseRelease("""{"version":"3.1.2","apkUrl":""}""", "3.1.1"))
        assertNull(AppUpdateManager.parseRelease("""{"version":"3.1.2"}""", "3.1.1"))
    }

    @Test fun defaultsApkNameWhenBlank() {
        val r = AppUpdateManager.parseRelease(json(apkName = ""), "3.1.1")
        assertEquals("maidong-ktv-3.1.2-arm.apk", r!!.apkName)
    }

    @Test fun stripsLeadingVFromVersion() {
        val r = AppUpdateManager.parseRelease(json(version = "v3.1.2"), "3.1.1")
        assertEquals("3.1.2", r!!.version)
    }

    @Test fun versionCompareHandlesMultipleSegments() {
        assertTrue(AppUpdateManager.compareVersions("3.1.2", "3.1.1") > 0)
        assertTrue(AppUpdateManager.compareVersions("3.2.0", "3.1.9") > 0)
        assertTrue(AppUpdateManager.compareVersions("3.1.1", "3.1.1") == 0)
        assertTrue(AppUpdateManager.compareVersions("3.1.0", "3.1.1") < 0)
    }
}
