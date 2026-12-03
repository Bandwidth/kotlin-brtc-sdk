package com.bandwidth.rtc.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkMonitorTest {

    @Test
    fun `initial onAvailable records active network without firing callbacks`() {
        val cm = mockk<ConnectivityManager>(relaxed = true)
        val context = mockk<Context> {
            every { getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        }
        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        every { cm.registerDefaultNetworkCallback(capture(callbackSlot)) } just Runs

        var availableCount = 0
        var changedCount = 0
        val monitor = AndroidNetworkMonitor(context)
        monitor.start(
            onNetworkAvailable = { availableCount++ },
            onNetworkChanged = { changedCount++ },
        )

        val net1 = mockk<Network> { every { networkHandle } returns 101L }
        callbackSlot.captured.onAvailable(net1)

        assertEquals(0, availableCount)
        assertEquals(0, changedCount)
    }

    @Test
    fun `switching to a different network handle fires both available and changed`() {
        val cm = mockk<ConnectivityManager>(relaxed = true)
        val context = mockk<Context> {
            every { getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        }
        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        every { cm.registerDefaultNetworkCallback(capture(callbackSlot)) } just Runs

        var availableCount = 0
        var changedCount = 0
        val monitor = AndroidNetworkMonitor(context)
        monitor.start(
            onNetworkAvailable = { availableCount++ },
            onNetworkChanged = { changedCount++ },
        )

        val wifi = mockk<Network> { every { networkHandle } returns 101L }
        val cellular = mockk<Network> { every { networkHandle } returns 202L }

        callbackSlot.captured.onAvailable(wifi)
        callbackSlot.captured.onAvailable(cellular)

        assertEquals(1, availableCount)
        assertEquals(1, changedCount)
    }

    @Test
    fun `same network handle re-announced fires available but not changed`() {
        val cm = mockk<ConnectivityManager>(relaxed = true)
        val context = mockk<Context> {
            every { getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        }
        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        every { cm.registerDefaultNetworkCallback(capture(callbackSlot)) } just Runs

        var availableCount = 0
        var changedCount = 0
        val monitor = AndroidNetworkMonitor(context)
        monitor.start(
            onNetworkAvailable = { availableCount++ },
            onNetworkChanged = { changedCount++ },
        )

        val wifi = mockk<Network> { every { networkHandle } returns 101L }
        callbackSlot.captured.onAvailable(wifi)
        callbackSlot.captured.onAvailable(wifi)

        assertEquals(1, availableCount)
        assertEquals(0, changedCount)
    }

    @Test
    fun `onLost followed by onAvailable on same handle fires both available and changed`() {
        val cm = mockk<ConnectivityManager>(relaxed = true)
        val context = mockk<Context> {
            every { getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        }
        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        every { cm.registerDefaultNetworkCallback(capture(callbackSlot)) } just Runs

        var availableCount = 0
        var changedCount = 0
        val monitor = AndroidNetworkMonitor(context)
        monitor.start(
            onNetworkAvailable = { availableCount++ },
            onNetworkChanged = { changedCount++ },
        )

        val net = mockk<Network> { every { networkHandle } returns 101L }
        callbackSlot.captured.onAvailable(net)
        callbackSlot.captured.onLost(net)
        callbackSlot.captured.onAvailable(net)

        assertEquals(1, availableCount)
        assertEquals(1, changedCount)
    }

    @Test
    fun `stop unregisters callback and drops late callbacks`() {
        val cm = mockk<ConnectivityManager>(relaxed = true)
        val context = mockk<Context> {
            every { getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        }
        val callbackSlot = slot<ConnectivityManager.NetworkCallback>()
        every { cm.registerDefaultNetworkCallback(capture(callbackSlot)) } just Runs

        var availableCount = 0
        var changedCount = 0
        val monitor = AndroidNetworkMonitor(context)
        monitor.start(
            onNetworkAvailable = { availableCount++ },
            onNetworkChanged = { changedCount++ },
        )

        val net1 = mockk<Network> { every { networkHandle } returns 101L }
        val net2 = mockk<Network> { every { networkHandle } returns 202L }
        callbackSlot.captured.onAvailable(net1)

        monitor.stop()
        monitor.stop() // idempotent

        callbackSlot.captured.onAvailable(net2)

        verify(exactly = 1) { cm.unregisterNetworkCallback(callbackSlot.captured) }
        assertEquals(0, availableCount)
        assertEquals(0, changedCount)
    }

    @Test
    fun `start catches SecurityException from ConnectivityManager gracefully`() {
        val cm = mockk<ConnectivityManager>(relaxed = true)
        val context = mockk<Context> {
            every { getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        }
        every { cm.registerDefaultNetworkCallback(any()) } throws SecurityException("missing permission")

        val monitor = AndroidNetworkMonitor(context)
        monitor.start(onNetworkAvailable = {}, onNetworkChanged = {})
        monitor.stop()

        verify(exactly = 0) { cm.unregisterNetworkCallback(any<ConnectivityManager.NetworkCallback>()) }
    }
}
