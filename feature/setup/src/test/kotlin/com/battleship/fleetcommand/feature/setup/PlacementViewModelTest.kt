// FILE: feature/setup/src/test/kotlin/com/battleship/fleetcommand/feature/setup/PlacementViewModelTest.kt
package com.battleship.fleetcommand.feature.setup

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import app.cash.turbine.test
import com.battleship.fleetcommand.core.domain.Coord
import com.battleship.fleetcommand.core.domain.model.GameMode
import com.battleship.fleetcommand.core.domain.player.Difficulty
import com.battleship.fleetcommand.core.domain.player.PlayerSlot
import com.battleship.fleetcommand.core.domain.ship.ShipId
import com.battleship.fleetcommand.core.testing.FakeFirebaseDatabase
import com.battleship.fleetcommand.core.testing.FakeGameRepository
import com.battleship.fleetcommand.core.testing.FakePreferencesRepository
import com.battleship.fleetcommand.core.testing.MainDispatcherRule
import com.battleship.fleetcommand.core.ui.model.CellDisplayState
import com.battleship.fleetcommand.feature.setup.PlacementViewModel.UiEffect
import com.battleship.fleetcommand.feature.setup.PlacementViewModel.UiEvent
import com.battleship.fleetcommand.navigation.ShipPlacementRoute
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import kotlin.time.Duration.Companion.seconds

// ── Shared with PlacementValidationTest ───────────────────────────────────────
// Cells are written as indices: row * 10 + column.

internal const val SAVED_STATE_ROUTES = "androidx.navigation.SavedStateHandleKt"

/** The placement screen's view model, opened with [route]. Needs [SAVED_STATE_ROUTES] mocked. */
internal fun openPlacement(
    route: ShipPlacementRoute,
    repo: FakeGameRepository = FakeGameRepository(),
): PlacementViewModel {
    val handle = SavedStateHandle()
    // toRoute() needs a real android.os.Bundle, which JVM tests lack, so its result is supplied here.
    every { handle.toRoute<ShipPlacementRoute>() } returns route
    return PlacementViewModel(handle, repo, FakeFirebaseDatabase(), FakePreferencesRepository())
}

internal fun PlacementViewModel.shipCells(): Set<Int> =
    uiState.value.board.cells.filter { it.state == CellDisplayState.SHIP }.map { it.coord.index }.toSet()

/** Sends the event and lets the view model handle it. */
internal fun TestScope.send(vm: PlacementViewModel, event: UiEvent) {
    vm.onEvent(event)
    runCurrent()
}

/**
 * Unit tests for [PlacementViewModel]: arranging the fleet, and what is saved when it is confirmed against
 * the AI or in Pass & Play. Which positions are allowed is in [PlacementValidationTest]. Sending the fleet
 * to Firebase is not covered: online play is switched off in v1.
 */
@ExtendWith(MainDispatcherRule::class)
class PlacementViewModelTest {

    private val repo = FakeGameRepository()
    private lateinit var vm: PlacementViewModel

    @BeforeEach
    fun setUp() = mockkStatic(SAVED_STATE_ROUTES)

    @AfterEach
    fun tearDown() {
        vm.viewModelScope.cancel()
        unmockkAll()
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun open(mode: GameMode = GameMode.AI, route: ShipPlacementRoute = ShipPlacementRoute(mode.name)) {
        vm = openPlacement(route, repo)
    }

    private fun TestScope.place(ship: ShipId, cell: Int) = send(vm, UiEvent.PlaceShip(ship, Coord(cell)))

    /** Presses AUTO and waits until the fleet is on the board. */
    private suspend fun TestScope.autoPlace() {
        send(vm, UiEvent.AutoPlace)
        vm.uiState.first { !it.isAutoPlacing }
    }

    private fun TestScope.placeFourShips() {
        place(ShipId.CARRIER, 0)
        place(ShipId.BATTLESHIP, 20)
        place(ShipId.CRUISER, 40)
        place(ShipId.SUBMARINE, 60)
    }

    private fun TestScope.placeFleet() {
        placeFourShips()
        place(ShipId.DESTROYER, 80)
    }

    private val fleetCells = setOf(0, 1, 2, 3, 4, 20, 21, 22, 23, 40, 41, 42, 60, 61, 62, 80, 81)

    private suspend fun savedCells(gameId: String, slot: PlayerSlot): Set<Int> =
        repo.getBoardState(gameId, slot).orEmpty().flatMap { it.occupiedCoords() }.map { it.index }.toSet()

    // ── Arranging the fleet ───────────────────────────────────────────────────

    @Test
    fun `a placed ship covers its cells on the board`() = runTest {
        open()

        place(ShipId.BATTLESHIP, 34)

        assertEquals(setOf(34, 35, 36, 37), vm.shipCells())
    }

    @Test
    fun `placing a ship again moves it`() = runTest {
        open()
        place(ShipId.CRUISER, 0)

        place(ShipId.CRUISER, 50)

        assertEquals(setOf(50, 51, 52), vm.shipCells())
        assertEquals(1, vm.uiState.value.placements.size)
    }

    @Test
    fun `a ship turned in the tray stands upright when it is placed`() = runTest {
        open()

        send(vm, UiEvent.RotateShip(ShipId.CRUISER))
        place(ShipId.CRUISER, 25)

        assertEquals(setOf(25, 35, 45), vm.shipCells())
    }

    @Test
    fun `turning a ship on the board keeps its first cell, and turning it again puts it back`() = runTest {
        open()
        place(ShipId.CRUISER, 25)

        send(vm, UiEvent.RotateShip(ShipId.CRUISER))
        assertEquals(setOf(25, 35, 45), vm.shipCells())

        send(vm, UiEvent.RotateShip(ShipId.CRUISER))
        assertEquals(setOf(25, 26, 27), vm.shipCells())
    }

    @Test
    fun `tapping a ship selects it, and tapping it again or placing it lets go`() = runTest {
        open()

        send(vm, UiEvent.SelectShip(ShipId.CRUISER))
        assertEquals(ShipId.CRUISER, vm.uiState.value.selectedShipId)
        send(vm, UiEvent.SelectShip(ShipId.CRUISER))
        assertNull(vm.uiState.value.selectedShipId)

        send(vm, UiEvent.SelectShip(ShipId.CRUISER))
        place(ShipId.CRUISER, 25)
        assertNull(vm.uiState.value.selectedShipId)
    }

    @Test
    fun `AUTO places a legal fleet every time, and it can be confirmed`() = runTest(timeout = 10.seconds) {
        open()
        place(ShipId.CARRIER, 0) // AUTO must replace this one, not add a second carrier

        repeat(50) { // the positions are random
            autoPlace()

            assertEquals(ShipId.entries, vm.uiState.value.placements.map { it.shipId }.sorted())
            assertEquals(17, vm.shipCells().size, "five ships on the board without overlap cover 17 cells")
            assertTrue(vm.uiState.value.canConfirm)
        }
    }

    @Test
    fun `a ship placed by AUTO keeps its direction when it is dragged`() = runTest(timeout = 10.seconds) {
        open()

        repeat(10) { // the directions are random
            autoPlace()

            for (ship in vm.uiState.value.placements) {
                send(vm, UiEvent.HoverShip(ship.shipId, ship.headCoord))
                assertEquals(ship.occupiedCoords().toSet(), vm.uiState.value.hoverCoords)
            }
        }
    }

    @Test
    fun `CLEAR empties the board, lets go of the selected ship and turns every ship back`() = runTest {
        open()
        send(vm, UiEvent.RotateShip(ShipId.CARRIER))
        place(ShipId.CARRIER, 9) // upright in the last column
        place(ShipId.BATTLESHIP, 20)
        place(ShipId.CRUISER, 40)
        place(ShipId.SUBMARINE, 60)
        place(ShipId.DESTROYER, 80)
        assertTrue(vm.uiState.value.canConfirm)
        send(vm, UiEvent.SelectShip(ShipId.CARRIER))

        send(vm, UiEvent.ClearAll)
        assertEquals(emptySet<Int>(), vm.shipCells())
        assertFalse(vm.uiState.value.canConfirm)
        assertNull(vm.uiState.value.selectedShipId)

        place(ShipId.CARRIER, 0)
        assertEquals(setOf(0, 1, 2, 3, 4), vm.shipCells())
    }

    // ── Confirming ────────────────────────────────────────────────────────────

    @Test
    fun `the fleet can only be confirmed once all five ships are placed`() = runTest {
        open()

        placeFourShips()
        assertFalse(vm.uiState.value.canConfirm)
        send(vm, UiEvent.ConfirmPlacement)
        assertTrue(repo.games.isEmpty(), "confirming too early must not start a game")

        place(ShipId.DESTROYER, 80)
        assertTrue(vm.uiState.value.canConfirm)
    }

    @Test
    fun `against the AI, confirming saves the game and my fleet and opens the battle`() = runTest {
        open(route = ShipPlacementRoute(mode = "AI", difficulty = "HARD"))
        placeFleet()

        vm.uiEffect.test {
            send(vm, UiEvent.ConfirmPlacement)

            val game = repo.games.values.single()
            assertEquals(UiEffect.NavigateToBattle(game.id), awaitItem())
            assertEquals(GameMode.AI, game.mode)
            assertEquals(Difficulty.HARD, game.difficulty)
            assertEquals(fleetCells, savedCells(game.id, PlayerSlot.ONE))
            assertNull(repo.getBoardState(game.id, PlayerSlot.TWO), "the enemy places its own fleet")
        }
    }

    @Test
    fun `without a chosen difficulty the AI plays at medium`() = runTest {
        open(route = ShipPlacementRoute(mode = "AI", difficulty = ""))
        placeFleet()

        send(vm, UiEvent.ConfirmPlacement)

        assertEquals(Difficulty.MEDIUM, repo.games.values.single().difficulty)
    }

    @Test
    fun `in Pass and Play, Player 1 confirms and hands the phone to Player 2`() = runTest {
        open(route = ShipPlacementRoute(mode = "LOCAL", player1Name = "Ada", player2Name = "Bob"))
        placeFleet()

        vm.uiEffect.test {
            send(vm, UiEvent.ConfirmPlacement)

            val game = repo.games.values.single()
            assertEquals(
                UiEffect.NavigateToHandOff(game.id, isP1HandOff = true, phase = "SETUP", toPlayerName = "Bob"),
                awaitItem(),
            )
            assertEquals(GameMode.LOCAL, game.mode)
            assertEquals("Ada" to "Bob", game.player1Name to game.player2Name)
            assertEquals(fleetCells, savedCells(game.id, PlayerSlot.ONE))
        }
    }

    @Test
    fun `in Pass and Play, Player 2's fleet joins the same game and Player 1 gets the phone back`() = runTest {
        open(route = ShipPlacementRoute("LOCAL", playerSlot = 1, gameId = "game-1", player1Name = "Ada", player2Name = "Bob"))
        placeFleet()

        vm.uiEffect.test {
            send(vm, UiEvent.ConfirmPlacement)

            assertEquals(
                UiEffect.NavigateToHandOff("game-1", isP1HandOff = false, phase = "SETUP", toPlayerName = "Ada"),
                awaitItem(),
            )
        }
        assertEquals(fleetCells, savedCells("game-1", PlayerSlot.TWO))
        assertNull(repo.getBoardState("game-1", PlayerSlot.ONE), "Player 1's fleet must not be overwritten")
        assertTrue(repo.games.isEmpty(), "Player 2 must not start a second game")
    }

    @Test
    fun `players who left their name blank are called Player 1 and Player 2`() = runTest {
        open(route = ShipPlacementRoute(mode = "LOCAL", player1Name = "", player2Name = " "))
        placeFleet()

        send(vm, UiEvent.ConfirmPlacement)

        val game = repo.games.values.single()
        assertEquals("Player 1" to "Player 2", game.player1Name to game.player2Name)
    }
}
