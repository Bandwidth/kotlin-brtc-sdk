package com.bandwidth.rtc.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class AndroidNetworkChangeMonitorTest {

    private val cm = mockk<ConnectivityManager>(relaxed = true)
    private val context = mockk<Context>(relaxed = true).also {
        every { it.getSystemService(ConnectivityManager::class.java) } returns cm
    }
    private val callback = slot<ConnectivityManager.NetworkCallback>()

    @After
    fun tearDown() {
        unmockkAll()
    }

    /** G6 O-7: only a network becoming available may start a recovery early, never one going away. */
    @Test
    fun `R-15 a new default network becoming available is reported, the network going away is not`() {
        every { cm.registerDefaultNetworkCallback(capture(callback)) } returns Unit
        val wifi = mockk<Network>()
        val cellular = mockk<Network>()
        val changes = mutableListOf<String>()
        val monitor = AndroidNetworkChangeMonitor(context)

        monitor.start { changes.add(it) }
        // The network in use when the monitor starts is not a change
        callback.captured.onAvailable(wifi)
        callback.captured.onLost(wifi)
        assertEquals(emptyList<String>(), changes)

        callback.captured.onAvailable(cellular)
        assertEquals(listOf("default network changed"), changes)

        monitor.stop()
        verify(exactly = 1) { cm.unregisterNetworkCallback(callback.captured) }
    }
}
