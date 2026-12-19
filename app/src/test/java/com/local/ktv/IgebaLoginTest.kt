package com.local.ktv

import org.junit.Assert.*
import org.junit.Test

/** i歌霸扫码登录与网络重试判定的纯逻辑测试。 */
class IgebaLoginTest {
    @Test fun retryOnlyOnRateLimitAndServerErrors() {
        assertTrue(IgebaAccount.shouldRetryStatus(429))
        assertTrue(IgebaAccount.shouldRetryStatus(500))
        assertTrue(IgebaAccount.shouldRetryStatus(502))
        assertTrue(IgebaAccount.shouldRetryStatus(503))
        assertFalse(IgebaAccount.shouldRetryStatus(200))
        assertFalse(IgebaAccount.shouldRetryStatus(400))
        assertFalse(IgebaAccount.shouldRetryStatus(403))
        assertFalse(IgebaAccount.shouldRetryStatus(404))
    }

    @Test fun multipleLoginAttemptsConfigured() {
        assertTrue(IgebaAccount.LOGIN_MAX_ATTEMPTS >= 3)
    }

    @Test fun scanPairingSessionIsOneShotAndExpires() {
        var now = 0L
        val session = OpenListMobileSession { now }
        val pairing = session.open()
        assertFalse(session.allows(" wrong"))
        assertTrue(session.allows(pairing))
        assertTrue(session.startSave(pairing))
        assertFalse(session.startSave(pairing))
        var applied = 0
        assertTrue(session.finishSave(pairing) { applied++ })
        assertFalse(session.allows(pairing))

        val second = session.open()
        now += 300_000_000_000L
        assertFalse(session.startSave(second))
    }
}
