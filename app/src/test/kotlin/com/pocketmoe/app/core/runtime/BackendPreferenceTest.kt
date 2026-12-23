package com.pocketmoe.app.core.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class BackendPreferenceTest {
    @Test
    fun autoTriesHexagonThenOpenClThenCpu() {
        assertEquals(
            listOf(RuntimeBackend.HEXAGON, RuntimeBackend.OPENCL, RuntimeBackend.CPU),
            BackendPreference.AUTO.candidates(),
        )
    }

    @Test
    fun manualPreferencesReturnOnlyTheirOwnBackend() {
        assertEquals(listOf(RuntimeBackend.HEXAGON), BackendPreference.HEXAGON.candidates())
        assertEquals(listOf(RuntimeBackend.OPENCL), BackendPreference.OPENCL.candidates())
        assertEquals(listOf(RuntimeBackend.CPU), BackendPreference.CPU.candidates())
    }
}
