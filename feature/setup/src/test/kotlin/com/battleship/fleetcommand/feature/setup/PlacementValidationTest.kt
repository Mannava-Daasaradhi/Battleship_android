// FILE: feature/setup/src/test/kotlin/com/battleship/fleetcommand/feature/setup/PlacementValidationTest.kt
package com.battleship.fleetcommand.feature.setup

import androidx.lifecycle.viewModelScope
import app.cash.turbine.test
import com.battleship.fleetcommand.core.domain.Coord
import com.battleship.fleetcommand.core.domain.ship.PlacementError
import com.battleship.fleetcommand.core.domain.ship.ShipId
import com.battleship.fleetcommand.core.testing.MainDispatcherRule
import com.battleship.fleetcommand.feature.setup.PlacementViewModel.UiEffect.ShowPlacementError
import com.battleship.fleetcommand.feature.setup.PlacementViewModel.UiEvent
import com.battleship.fleetcommand.navigation.ShipPlacementRoute
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/**
 * Which ship positions the placement screen accepts, and what it highlights while a ship is dragged.
 * The rules themselves are tested in core:domain; these tests check that the screen applies them.
 */
@ExtendWith(MainDispatcherRule::class)
class PlacementValidationTest {

    private lateinit var vm: PlacementViewModel

    @BeforeEach
    fun setUp() {
        mockkStatic(SAVED_STATE_ROUTES)
        vm = openPlacement(ShipPlacementRoute(mode = "AI"))
    }

    @AfterEach
    fun tearDown() {
        vm.viewModelScope.cancel()
        unmockkAll()
    }

    private fun TestScope.place(ship: ShipId, cell: Int) = send(vm, UiEvent.PlaceShip(ship, Coord(cell)))
    private fun TestScope.rotate(ship: ShipId) = send(vm, UiEvent.RotateShip(ship))
    private fun TestScope.hover(ship: ShipId, cell: Int) = send(vm, UiEvent.HoverShip(ship, Coord(cell)))

    private fun hoverCells() = vm.uiState.value.hoverCoords.map { it.index }.toSet()

    // ── Placing ───────────────────────────────────────────────────────────────

    @Test
    fun `a ship may reach the right edge but not stick out over it`() = runTest {
        vm.uiEffect.test {
            place(ShipId.CARRIER, 6) // columns 6 to 10
            assertEquals(ShowPlacementError(PlacementError.OutOfBounds), awaitItem())
        }
        assertEquals(emptySet<Int>(), vm.shipCells())

        place(ShipId.CARRIER, 5) // columns 5 to 9
        assertEquals(setOf(5, 6, 7, 8, 9), vm.shipCells())
    }

    @Test
    fun `an upright ship may reach the bottom edge but not stick out over it`() = runTest {
        rotate(ShipId.CARRIER)

        vm.uiEffect.test {
            place(ShipId.CARRIER, 60) // rows 6 to 10
            assertEquals(ShowPlacementError(PlacementError.OutOfBounds), awaitItem())
        }
        assertEquals(emptySet<Int>(), vm.shipCells())

        place(ShipId.CARRIER, 50) // rows 5 to 9
        assertEquals(setOf(50, 60, 70, 80, 90), vm.shipCells())
    }

    @Test
    fun `a ship cannot be placed on top of another`() = runTest {
        place(ShipId.CARRIER, 0)

        vm.uiEffect.test {
            place(ShipId.CRUISER, 4) // the carrier's last cell
            assertEquals(ShowPlacementError(PlacementError.OverlapsExistingShip(ShipId.CARRIER)), awaitItem())
        }

        assertEquals(setOf(0, 1, 2, 3, 4), vm.shipCells())
    }

    @Test
    fun `ships may touch`() = runTest {
        place(ShipId.CRUISER, 0)
        place(ShipId.SUBMARINE, 3)

        assertEquals(setOf(0, 1, 2, 3, 4, 5), vm.shipCells())
    }

    @Test
    fun `a ship may move onto cells it already covers`() = runTest {
        place(ShipId.CARRIER, 0)
        place(ShipId.CARRIER, 1)

        assertEquals(setOf(1, 2, 3, 4, 5), vm.shipCells())
    }

    // ── Turning ───────────────────────────────────────────────────────────────

    @Test
    fun `a ship that would stick out when turned stays as it is`() = runTest {
        place(ShipId.CARRIER, 80)

        rotate(ShipId.CARRIER)

        assertEquals(setOf(80, 81, 82, 83, 84), vm.shipCells())
    }

    @Test
    fun `a ship that would hit another when turned stays as it is`() = runTest {
        place(ShipId.CARRIER, 0)
        place(ShipId.DESTROYER, 10)

        rotate(ShipId.CARRIER)

        assertEquals(setOf(0, 1, 2, 3, 4, 10, 11), vm.shipCells())
    }

    // ── Dragging ──────────────────────────────────────────────────────────────

    @Test
    fun `dragging over a free spot highlights it as allowed`() = runTest {
        hover(ShipId.CRUISER, 25)

        assertEquals(setOf(25, 26, 27), hoverCells())
        assertTrue(vm.uiState.value.hoverValid)
    }

    @Test
    fun `dragging an upright ship highlights an upright spot`() = runTest {
        rotate(ShipId.CRUISER)

        hover(ShipId.CRUISER, 25)

        assertEquals(setOf(25, 35, 45), hoverCells())
    }

    @Test
    fun `dragging a ship over cells it already covers is allowed`() = runTest {
        place(ShipId.CRUISER, 25)

        hover(ShipId.CRUISER, 26)

        assertTrue(vm.uiState.value.hoverValid)
    }

    @Test
    fun `dragging over another ship highlights the spot as not allowed`() = runTest {
        place(ShipId.CARRIER, 20)

        hover(ShipId.CRUISER, 24)

        assertEquals(setOf(24, 25, 26), hoverCells())
        assertFalse(vm.uiState.value.hoverValid)
    }

    @Test
    fun `dragging over the edge highlights only the cells on the board, as not allowed`() = runTest {
        hover(ShipId.CRUISER, 28)

        assertEquals(setOf(28, 29), hoverCells()) // not 30, the start of the next row
        assertFalse(vm.uiState.value.hoverValid)
    }

    @Test
    fun `the highlight goes away when the ship leaves the grid, is dropped or CLEAR is pressed`() = runTest {
        hover(ShipId.CRUISER, 25)
        hover(ShipId.CRUISER, -1) // what the screen sends for a finger outside the grid
        assertEquals(emptySet<Int>(), hoverCells())
        assertFalse(vm.uiState.value.hoverValid)

        hover(ShipId.CRUISER, 25)
        send(vm, UiEvent.ClearHover) // what the screen sends for a drop outside the grid
        assertEquals(emptySet<Int>(), hoverCells())

        hover(ShipId.CRUISER, 25)
        place(ShipId.CRUISER, 25)
        assertEquals(emptySet<Int>(), hoverCells())

        hover(ShipId.CRUISER, 25)
        send(vm, UiEvent.ClearAll)
        assertEquals(emptySet<Int>(), hoverCells())
    }
}
