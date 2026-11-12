package com.connor.wearvoice

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The first-frame decision (MainActivity.initialUiState): a granted
 * mic permission must render Recording on frame one, never the gray
 * "Mic permission" screen. Regression test for the launch flash where
 * the state was seeded as NeedPermission and only corrected by a
 * LaunchedEffect after the first composition.
 */
class InitialUiStateTest {

    @Test
    fun grantedPermissionStartsOnRecording() {
        assertEquals(UiState.Recording(0), initialUiState(permissionGranted = true))
    }

    @Test
    fun missingPermissionStartsOnNeedPermission() {
        assertEquals(UiState.NeedPermission, initialUiState(permissionGranted = false))
    }
}
