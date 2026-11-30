package com.mowazze3.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilitiesTest {
    @Test
    fun `root exposes kernel blocking, speed limits, and ttl while shizuku does not`() {
        val root = PermissionLevel.ROOT.capabilities()
        assertTrue(root.blockClient)
        assertTrue(root.limitSpeed)
        assertTrue(root.setTtl)

        val shizuku = PermissionLevel.SHIZUKU.capabilities()
        assertFalse(shizuku.blockClient)
        assertFalse(shizuku.limitSpeed)
        assertFalse(shizuku.perClientUsage)
        assertFalse(shizuku.setTtl)

        val noRoot = PermissionLevel.NO_ROOT.capabilities()
        assertFalse(noRoot.blockClient)
        assertFalse(noRoot.limitSpeed)
        assertTrue(noRoot.perClientUsage)
        assertFalse(noRoot.setTtl)
    }

    @Test
    fun `only no root offers the upgrade sheet`() {
        assertTrue(PermissionLevel.NO_ROOT.canUpgradeForControl)
        assertFalse(PermissionLevel.SHIZUKU.canUpgradeForControl)
        assertFalse(PermissionLevel.ROOT.canUpgradeForControl)
    }
}
