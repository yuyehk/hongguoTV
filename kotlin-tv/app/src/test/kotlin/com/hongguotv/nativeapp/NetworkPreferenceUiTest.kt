// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.ContentRepository
import com.hongguotv.core.NetworkEgress
import com.hongguotv.core.NetworkProtocol
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.UnknownHostException
import okhttp3.Dns
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class NetworkPreferenceUiTest {
    private fun choose(activity: MainActivity, name: String) {
        val tools = MainActivity::class.java.getDeclaredField("featureTools").apply { isAccessible = true }
            .get(activity) as FeatureTools
        tools.show()
        val menu = ShadowAlertDialog.getLatestAlertDialog().listView
        val index = (0 until menu.count).firstOrNull { menu.adapter.getItem(it).toString().startsWith("网络协议") }
        assertNotNull("工具中应提供设备级网络协议选择", index)
        menu.performItemClick(null, index!!, menu.adapter.getItemId(index))
        val settings = ShadowAlertDialog.getLatestAlertDialog().listView
        val selected = (0 until settings.count).single { settings.adapter.getItem(it) == name }
        settings.performItemClick(null, selected, settings.adapter.getItemId(selected))
    }

    @Test fun existingContentClientAdoptsChoiceAndRestoresAutomaticDns() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val current = ContentRepository().http.dns
            assertTrue(current.lookup("::1").single() is Inet6Address)
            choose(controller.get(), "仅 IPv4")
            assertTrue(current.lookup("127.0.0.1").single() is Inet4Address)
            assertThrows(UnknownHostException::class.java) { current.lookup("::1") }
            assertThrows(UnknownHostException::class.java) { ContentRepository().http.dns.lookup("::1") }
            assertTrue(Dns.SYSTEM.lookup("::1").single() is Inet6Address)
            val local = FeaturePreferences(controller.get())
            assertEquals(NetworkProtocol.IPV4, local.networkProtocol)
            val backup = local.export()
            assertFalse(org.json.JSONObject(backup).has("networkProtocol"))
            local.restore(backup, restoreOptions = true)
            assertEquals(NetworkProtocol.IPV4, local.networkProtocol)
            NetworkEgress.select(NetworkProtocol.AUTO)
            val restarted = Robolectric.buildActivity(MainActivity::class.java).create()
            try {
                assertThrows(UnknownHostException::class.java) { current.lookup("::1") }
            } finally { restarted.destroy() }
            choose(controller.get(), "自动")
            assertTrue(current.lookup("::1").single() is Inet6Address)
        } finally {
            NetworkEgress.select(NetworkProtocol.AUTO)
            controller.destroy()
        }
    }
}
