package com.pocketmoe.app.core.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class KvCacheModeTest {
    @Test
    fun mapsSettingsKeysCaseInsensitivelyWithAutoFallback() {
        assertEquals(KvCacheMode.AUTO, KvCacheMode.fromKey("auto"))
        assertEquals(KvCacheMode.AUTO, KvCacheMode.fromKey(null))
        assertEquals(KvCacheMode.AUTO, KvCacheMode.fromKey("unsupported"))
        assertEquals(KvCacheMode.F16, KvCacheMode.fromKey("F16"))
        assertEquals(KvCacheMode.Q8_0, KvCacheMode.fromKey(" q8_0 "))
        assertEquals(KvCacheMode.Q4_0, KvCacheMode.fromKey("q4_0"))
    }

    @Test
    fun nativeCodesMatchNativeContract() {
        assertEquals(0, KvCacheMode.AUTO.nativeCode)
        assertEquals(1, KvCacheMode.F16.nativeCode)
        assertEquals(2, KvCacheMode.Q8_0.nativeCode)
        assertEquals(3, KvCacheMode.Q4_0.nativeCode)
        assertEquals(KvCacheMode.Q8_0, KvCacheMode.fromNativeCode(2))
        assertEquals(KvCacheMode.Q4_0, KvCacheMode.fromNativeCode(3))
        assertEquals(KvCacheMode.AUTO, KvCacheMode.fromNativeCode(99))
    }
}
