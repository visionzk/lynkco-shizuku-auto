package io.github.lkyauto.lynkco.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DynamicDockRulesTest {

    @Test
    fun `MainDockTab labels match exact Chinese copy`() {
        assertEquals("爱车", MainDockTab.CAR.label)
        assertEquals("车控", MainDockTab.CONTROL.label)
        assertEquals("行程", MainDockTab.TRIP.label)
        assertEquals("服务", MainDockTab.SERVICE.label)
    }

    @Test
    fun `gric disabled always collapses to single SERVICE tab regardless of rc and service flags`() {
        val combinations = listOf(
            false to false,
            false to true,
            true to false,
            true to true
        )
        for ((rcEnabled, serviceEnabled) in combinations) {
            val tabs = resolveDockTabs(
                gricEnabled = false,
                remoteControlEnabled = rcEnabled,
                serviceEnabled = serviceEnabled
            )
            assertEquals(
                "Expected [SERVICE] when gric=false, rc=$rcEnabled, service=$serviceEnabled",
                listOf(MainDockTab.SERVICE),
                tabs
            )
            assertFalse(
                "Expected capsule hidden when gric=false, rc=$rcEnabled, service=$serviceEnabled",
                shouldShowDockCapsule(tabs)
            )
        }
    }

    @Test
    fun `gric enabled with rc true and service true yields all 4 tabs in canonical order`() {
        val tabs = resolveDockTabs(
            gricEnabled = true,
            remoteControlEnabled = true,
            serviceEnabled = true
        )
        assertEquals(
            listOf(
                MainDockTab.CAR,
                MainDockTab.CONTROL,
                MainDockTab.TRIP,
                MainDockTab.SERVICE
            ),
            tabs
        )
        assertTrue(shouldShowDockCapsule(tabs))
    }

    @Test
    fun `gric enabled with rc true and service false yields 3 tabs without SERVICE`() {
        val tabs = resolveDockTabs(
            gricEnabled = true,
            remoteControlEnabled = true,
            serviceEnabled = false
        )
        assertEquals(
            listOf(
                MainDockTab.CAR,
                MainDockTab.CONTROL,
                MainDockTab.TRIP
            ),
            tabs
        )
        assertTrue(shouldShowDockCapsule(tabs))
    }

    @Test
    fun `gric enabled with rc false and service true yields 3 tabs without CONTROL`() {
        val tabs = resolveDockTabs(
            gricEnabled = true,
            remoteControlEnabled = false,
            serviceEnabled = true
        )
        assertEquals(
            listOf(
                MainDockTab.CAR,
                MainDockTab.TRIP,
                MainDockTab.SERVICE
            ),
            tabs
        )
        assertTrue(shouldShowDockCapsule(tabs))
    }

    @Test
    fun `gric enabled with rc false and service false yields 2 vehicle tabs CAR and TRIP`() {
        val tabs = resolveDockTabs(
            gricEnabled = true,
            remoteControlEnabled = false,
            serviceEnabled = false
        )
        assertEquals(
            listOf(
                MainDockTab.CAR,
                MainDockTab.TRIP
            ),
            tabs
        )
        assertTrue(shouldShowDockCapsule(tabs))
    }

    @Test
    fun `all 8 boolean combinations satisfy hard size cap 1 to 4 and exclusion invariants`() {
        val booleans = listOf(false, true)
        var checked = 0
        for (gric in booleans) {
            for (rc in booleans) {
                for (service in booleans) {
                    checked++
                    val tabs = resolveDockTabs(
                        gricEnabled = gric,
                        remoteControlEnabled = rc,
                        serviceEnabled = service
                    )
                    assertTrue("Tab count must be >= 1", tabs.isNotEmpty())
                    assertTrue("Tab count must be <= 4, got ${tabs.size}", tabs.size <= 4)
                    assertEquals("Tabs must be unique", tabs.distinct().size, tabs.size)
                    if (!rc) {
                        assertFalse(
                            "CONTROL must never appear when remoteControlEnabled=false",
                            MainDockTab.CONTROL in tabs
                        )
                    }
                    if (!gric) {
                        assertEquals(listOf(MainDockTab.SERVICE), tabs)
                    }
                    assertEquals(tabs.size > 1, shouldShowDockCapsule(tabs))
                }
            }
        }
        assertEquals(8, checked)
    }

    @Test
    fun `resolveActiveDockTab preserves current tab when visible and falls back to first visible tab when hidden`() {
        val allFour = listOf(
            MainDockTab.CAR,
            MainDockTab.CONTROL,
            MainDockTab.TRIP,
            MainDockTab.SERVICE
        )
        for (tab in allFour) {
            assertEquals(tab, resolveActiveDockTab(tab, allFour))
        }

        val noControl = listOf(MainDockTab.CAR, MainDockTab.TRIP, MainDockTab.SERVICE)
        assertEquals(MainDockTab.CAR, resolveActiveDockTab(MainDockTab.CONTROL, noControl))
        assertEquals(MainDockTab.TRIP, resolveActiveDockTab(MainDockTab.TRIP, noControl))

        val noService = listOf(MainDockTab.CAR, MainDockTab.CONTROL, MainDockTab.TRIP)
        assertEquals(MainDockTab.CAR, resolveActiveDockTab(MainDockTab.SERVICE, noService))

        val serviceOnly = listOf(MainDockTab.SERVICE)
        assertEquals(MainDockTab.SERVICE, resolveActiveDockTab(MainDockTab.CAR, serviceOnly))
        assertEquals(MainDockTab.SERVICE, resolveActiveDockTab(MainDockTab.CONTROL, serviceOnly))
        assertEquals(MainDockTab.SERVICE, resolveActiveDockTab(MainDockTab.SERVICE, serviceOnly))

        assertEquals(MainDockTab.SERVICE, resolveActiveDockTab(MainDockTab.CAR, emptyList()))
    }

    @Test
    fun `computeMagneticDockPosition has exact centers monotonic pull slower detent and bounded edge overload`() {
        // Exact integer centers produce zero offset and zero edge overload
        for (idx in 0..3) {
            val st = computeMagneticDockPosition(rawIndex = idx.toFloat(), tabCount = 4)
            assertEquals(idx.toFloat(), st.visualIndex, 1e-5f)
            assertEquals(idx, st.hoveredIndex)
            assertEquals(0f, st.edgeOverload, 1e-5f)
        }

        // Strictly monotonic across [0f, 3f]
        var prev = -1f
        for (step in 0..300) {
            val raw = step / 100f
            val st = computeMagneticDockPosition(rawIndex = raw, tabCount = 4)
            assertTrue("Expected visualIndex strictly increasing at raw=$raw (prev=$prev, cur=${st.visualIndex})", st.visualIndex >= prev)
            assertTrue("visualIndex out of bounds at raw=$raw", st.visualIndex in 0f..3f)
            assertEquals("No edge overload inside bounds at raw=$raw", 0f, st.edgeOverload, 1e-5f)
            prev = st.visualIndex
        }

        // Magnetic detent: slope around tab center (raw 1.0 -> 1.05) must be smaller than slope at midpoint (raw 1.45 -> 1.50)
        val centerMove = computeMagneticDockPosition(1.05f, 4).visualIndex - computeMagneticDockPosition(1.00f, 4).visualIndex
        val midpointMove = computeMagneticDockPosition(1.50f, 4).visualIndex - computeMagneticDockPosition(1.45f, 4).visualIndex
        assertTrue("Expected magnetic detent slow-down at tab center ($centerMove < $midpointMove)", centerMove < midpointMove)

        // Symmetric bounded rubber-band edge overload past left & right edges
        val leftLight = computeMagneticDockPosition(-0.2f, 4)
        val leftHeavy = computeMagneticDockPosition(-2.0f, 4)
        val rightLight = computeMagneticDockPosition(3.2f, 4)
        val rightHeavy = computeMagneticDockPosition(5.0f, 4)
        assertEquals(0f, leftLight.visualIndex, 1e-5f)
        assertEquals(0, leftLight.hoveredIndex)
        assertTrue("Left overload must be negative", leftLight.edgeOverload < 0f)
        assertTrue("Deeper left pull yields stronger overload", leftHeavy.edgeOverload < leftLight.edgeOverload)
        assertTrue("Left overload must be bounded", leftHeavy.edgeOverload > -0.30f)

        assertEquals(3f, rightLight.visualIndex, 1e-5f)
        assertEquals(3, rightLight.hoveredIndex)
        assertEquals(-leftLight.edgeOverload, rightLight.edgeOverload, 1e-5f)
        assertEquals(-leftHeavy.edgeOverload, rightHeavy.edgeOverload, 1e-5f)
        assertTrue("Right overload must be bounded", rightHeavy.edgeOverload < 0.30f)

        // Safe handling of degenerate tabCount and non-finite inputs
        val single = computeMagneticDockPosition(0.5f, tabCount = 1)
        assertEquals(DockDragState(0f, 0, 0f), single)
        assertEquals(DockDragState(0f, 0, 0f), computeMagneticDockPosition(Float.NaN, 4))
        assertEquals(DockDragState(0f, 0, 0f), computeMagneticDockPosition(Float.POSITIVE_INFINITY, 4))
    }
}
