package com.user.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyRulesTest {
    private val app = "com.example.shop"

    @Test fun payButtonAsks() {
        val button = ScreenNode(click = true, right = 300, bottom = 100)
        val label = ScreenNode(text = "Pay ₹500", left = 10, top = 10, right = 200, bottom = 80)
        assertTrue(SafetyRules.checkNode(app, label) is Verdict.Confirm)
        assertTrue(SafetyRules.checkPoint(app, 250, 50, listOf(button, label)) is Verdict.Confirm)
    }

    @Test fun iconWithDeleteIdAsks() {
        val node = ScreenNode(id = "com.example:id/btn_delete", click = true, right = 50, bottom = 50)
        assertTrue(SafetyRules.checkNode(app, node) is Verdict.Confirm)
    }

    @Test fun normalButtonIsAllowed() {
        val node = ScreenNode(text = "Search", click = true, right = 50, bottom = 50)
        assertEquals(Verdict.Allow, SafetyRules.checkNode(app, node))
    }

    @Test fun protectedAppsAreBlocked() {
        listOf("com.phonepe.app", "com.android.settings", "com.some.mybank", null).forEach {
            assertTrue("$it", SafetyRules.checkScreen(it) is Verdict.Block)
        }
    }

    @Test fun destructiveShellIsBlocked() {
        listOf(
            "rm -rf /sdcard", "rm -r -f /sdcard/x", "r''m -rf /", "echo hi; rm -fr /sdcard",
            "pm uninstall com.user.agent", "cmd package uninstall android",
            "settings put global development_settings_enabled 0", "input tap 1 2",
            "/system/bin/input tap 1 2", "reboot"
        ).forEach { assertTrue(it, SafetyRules.checkShell(it) is Verdict.Block) }
    }

    @Test fun knownShellIsAllowed() {
        listOf(
            "svc wifi disable", "svc data enable", "am force-stop com.spotify.music",
            "cmd connectivity airplane-mode enable", "cmd media_session volume --set 5"
        ).forEach { assertEquals(it, Verdict.Allow, SafetyRules.checkShell(it)) }
    }

    @Test fun otherShellAsks() {
        listOf("ls /sdcard", "svc wifi disable; ls", "svc wifi disable\nls").forEach {
            assertTrue(it, SafetyRules.checkShell(it) is Verdict.Confirm)
        }
    }

    @Test fun intents() {
        assertTrue(SafetyRules.checkIntent("android.intent.action.VIEW", null, "upi://pay") is Verdict.Block)
        assertTrue(SafetyRules.checkIntent("android.intent.action.CALL", null, "tel:1") is Verdict.Confirm)
        assertEquals(Verdict.Allow, SafetyRules.checkIntent("android.intent.action.VIEW", null, "https://a.com"))
    }
}
