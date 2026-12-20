package com.dincer552.tvremote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SamsungConnectionPolicyTest {
    @Test
    fun savedTokenPairingChallengeIsRetriedButFirstPairingIsNotAutoAuthenticated() {
        assertTrue(SamsungConnectionPolicy.shouldRetryPairingClose(tokenWasSent = true, approvalWasPending = true))
        assertFalse(SamsungConnectionPolicy.shouldRetryPairingClose(tokenWasSent = false, approvalWasPending = true))
        assertFalse(SamsungConnectionPolicy.shouldRetryPairingClose(tokenWasSent = true, approvalWasPending = false))
    }

    @Test
    fun firstPairingRetriesWithoutSendingOrInventingAToken() {
        assertEquals(2, SamsungConnectionPolicy.initialPairingRetryDelaySeconds(1))
        assertEquals(4, SamsungConnectionPolicy.initialPairingRetryDelaySeconds(2))
        assertEquals(8, SamsungConnectionPolicy.initialPairingRetryDelaySeconds(3))
        assertEquals(null, SamsungConnectionPolicy.initialPairingRetryDelaySeconds(4))
        assertEquals(3, SamsungConnectionPolicy.MAX_INITIAL_PAIRING_RETRIES)
    }

    @Test
    fun pairingRetryUsesBoundedBackoffAndStopsAfterFiveRetries() {
        assertEquals(5, SamsungConnectionPolicy.pairingRetryDelaySeconds(1))
        assertEquals(10, SamsungConnectionPolicy.pairingRetryDelaySeconds(2))
        assertEquals(20, SamsungConnectionPolicy.pairingRetryDelaySeconds(3))
        assertEquals(30, SamsungConnectionPolicy.pairingRetryDelaySeconds(4))
        assertEquals(30, SamsungConnectionPolicy.pairingRetryDelaySeconds(5))
        assertEquals(null, SamsungConnectionPolicy.pairingRetryDelaySeconds(6))
        assertEquals(5, SamsungConnectionPolicy.MAX_PAIRING_RETRIES)
    }

    @Test
    fun wifiRestoreWaitsForNetworkStabilization() {
        assertEquals(1_200L, SamsungConnectionPolicy.WIFI_RESTORE_STABILIZATION_MS)
    }
}
