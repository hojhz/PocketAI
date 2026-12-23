package com.pocketmoe.app.core.device

import com.pocketmoe.app.core.model.DeviceProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceGovernorTest {
    private fun profile(totalGb: Long) = DeviceProfile(
        manufacturer = "Xiaomi",
        model = "K100 Pro Max",
        socModel = "Snapdragon 8 Elite Gen 5",
        androidRelease = "16",
        sdkInt = 36,
        supportedAbis = listOf("arm64-v8a"),
        cpuCores = 8,
        totalRamBytes = totalGb * DeviceGovernor.GIB,
        availableRamBytes = totalGb * DeviceGovernor.GIB / 2,
        lowMemory = false,
        totalStorageBytes = 256 * DeviceGovernor.GIB,
        freeStorageBytes = 100 * DeviceGovernor.GIB,
        thermalStatus = 0,
        batteryPercent = 80,
        powerSaveMode = false,
    )

    @Test fun twelveGbUsesSafeFourKPreset() {
        val p = DeviceGovernor.presetFor(profile(12))
        assertEquals("12GB 安全档", p.label)
        assertEquals(4096, p.contextTokens)
        assertEquals(1, p.maxParallel)
        assertEquals(7 * DeviceGovernor.GIB, p.appBudgetBytes)
    }

    @Test fun largerAndSmallerDevicesGetDifferentPresets() {
        assertEquals(8192, DeviceGovernor.presetFor(profile(16)).contextTokens)
        assertEquals(2048, DeviceGovernor.presetFor(profile(8)).contextTokens)
        assertEquals(1024, DeviceGovernor.presetFor(profile(4)).contextTokens)
    }

    @Test fun memoryPressureShrinksThenUnloads() {
        assertEquals(4096, DeviceGovernor.contextAfterPressure(4096, MemoryPressureLevel.NORMAL))
        assertEquals(2048, DeviceGovernor.contextAfterPressure(4096, MemoryPressureLevel.MODERATE))
        assertEquals(0, DeviceGovernor.contextAfterPressure(4096, MemoryPressureLevel.CRITICAL))
    }

    @Test fun twelveGbBudgetKeepsSystemReserve() {
        val b = DeviceGovernor.budgetFor(profile(12))
        assertEquals((3.5 * DeviceGovernor.GIB).toLong(), b.systemReserveBytes)
        assertEquals(7 * DeviceGovernor.GIB, b.appBudgetBytes)
    }

    @Test fun modelMustFitBudgetAndStorage() {
        assertTrue(DeviceGovernor.modelFits(profile(12), 2L * DeviceGovernor.GIB))
        assertFalse(DeviceGovernor.modelFits(profile(12), 9L * DeviceGovernor.GIB))
        assertFalse(DeviceGovernor.canRaiseContext(profile(8), 4096))
        assertTrue(DeviceGovernor.canRaiseContext(profile(12), 4096))
    }

    @Test fun manualTiersSelectExpectedContextAndBudget() {
        val p = profile(10)
        assertEquals("low", DeviceGovernor.tierFor(profile(4)))
        assertEquals("8gb", DeviceGovernor.tierFor(profile(10)))
        assertEquals("12gb", DeviceGovernor.tierFor(profile(12)))
        assertEquals("16gb", DeviceGovernor.tierFor(profile(16)))

        assertEquals(1024, DeviceGovernor.presetForTier(p, "low").contextTokens)
        assertEquals(2048, DeviceGovernor.presetForTier(p, "8gb").contextTokens)
        assertEquals(4096, DeviceGovernor.presetForTier(p, "12gb").contextTokens)
        assertEquals(8192, DeviceGovernor.presetForTier(p, "16gb").contextTokens)
        assertEquals(
            DeviceGovernor.presetFor(p).contextTokens,
            DeviceGovernor.presetForTier(p, "unknown").contextTokens,
        )
    }
}
