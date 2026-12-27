package io.github.lkyauto.lynkco.ui

import io.github.lkyauto.lynkco.protocol.RemoteControlEngine
import io.github.lkyauto.lynkco.state.DEFAULT_HOME_QUICK_ACTIONS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeQuickControlsTest {

    @Test
    fun defaultQuickActionsMatchUserContractAndAllCatalogActionsExistInEngine() {
        assertEquals(
            listOf("lock_doors", "unlock_doors", "climate_toggle", "find_car_flash"),
            DEFAULT_HOME_QUICK_ACTIONS
        )
        assertEquals(4, HOME_QUICK_ACTION_SLOT_COUNT)

        val ids = HOME_QUICK_ACTION_CATALOG.map { it.id }
        assertEquals("Catalog IDs must be unique", ids.distinct().size, ids.size)
        for (spec in HOME_QUICK_ACTION_CATALOG) {
            assertTrue("${spec.id} must map to at least one protocol action", spec.protocolActions.isNotEmpty())
            for (protocolAction in spec.protocolActions) {
                assertTrue(
                    "Protocol action '$protocolAction' from '${spec.id}' missing in RemoteControlEngine",
                    protocolAction in RemoteControlEngine.REMOTE_CONTROL_ACTIONS
                )
            }
        }
    }

    @Test
    fun normalizeHomeQuickActionsDeduplicatesAndBackfillsCorruptInputs() {
        assertEquals(DEFAULT_HOME_QUICK_ACTIONS, normalizeHomeQuickActions(null))
        assertEquals(DEFAULT_HOME_QUICK_ACTIONS, normalizeHomeQuickActions(emptyList()))
        assertEquals(
            listOf("unlock_trunk", "seat_heat", "lock_doors", "unlock_doors"),
            normalizeHomeQuickActions(listOf("unlock_trunk", "unknown_x", "seat_heat", "unlock_trunk"))
        )
        assertEquals(
            4,
            normalizeHomeQuickActions(listOf("a", "b", "c", "d", "e")).size
        )
    }

    @Test
    fun replaceAndMoveQuickActionsSwapWithoutDuplicates() {
        val base = DEFAULT_HOME_QUICK_ACTIONS

        // Replace slot 3 with a new action
        val replaced = replaceHomeQuickAction(base, slotIndex = 3, newActionId = "unlock_trunk")
        assertEquals(
            listOf("lock_doors", "unlock_doors", "climate_toggle", "unlock_trunk"),
            replaced
        )

        // Assigning an action already at slot 0 to slot 2 cleanly swaps them
        val swapped = replaceHomeQuickAction(replaced, slotIndex = 2, newActionId = "lock_doors")
        assertEquals(
            listOf("climate_toggle", "unlock_doors", "lock_doors", "unlock_trunk"),
            swapped
        )

        // Move slot 3 to slot 0
        val movedLeft = moveHomeQuickAction(base, fromIndex = 3, toIndex = 0)
        assertEquals(
            listOf("find_car_flash", "lock_doors", "unlock_doors", "climate_toggle"),
            movedLeft
        )

        // Move slot 0 to slot 2
        val movedRight = moveHomeQuickAction(base, fromIndex = 0, toIndex = 2)
        assertEquals(
            listOf("unlock_doors", "climate_toggle", "lock_doors", "find_car_flash"),
            movedRight
        )

        // Invalid bounds are safe no-ops
        assertEquals(base, replaceHomeQuickAction(base, slotIndex = 9, newActionId = "seat_heat"))
        assertEquals(base, replaceHomeQuickAction(base, slotIndex = 0, newActionId = "nonexistent"))
        assertEquals(base, moveHomeQuickAction(base, fromIndex = -1, toIndex = 2))
    }
}
