// FILE: feature/game/src/test/kotlin/com/battleship/fleetcommand/feature/game/BattleViewModelTest.kt
package com.battleship.fleetcommand.feature.game

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import app.cash.turbine.test
import com.battleship.fleetcommand.core.ai.AiStrategy
import com.battleship.fleetcommand.core.ai.AiStrategyFactory
import com.battleship.fleetcommand.core.domain.Coord
import com.battleship.fleetcommand.core.domain.Orientation.Horizontal
import com.battleship.fleetcommand.core.domain.Orientation.Vertical
import com.battleship.fleetcommand.core.domain.board.Board
import com.battleship.fleetcommand.core.domain.board.CellState
import com.battleship.fleetcommand.core.domain.engine.FireResult
import com.battleship.fleetcommand.core.domain.engine.GameEngine
import com.battleship.fleetcommand.core.domain.model.GameMode
import com.battleship.fleetcommand.core.domain.player.Difficulty
import com.battleship.fleetcommand.core.domain.player.PlayerSlot
import com.battleship.fleetcommand.core.domain.ship.ShipId
import com.battleship.fleetcommand.core.domain.ship.ShipPlacement
import com.battleship.fleetcommand.core.testing.FakeGameRepository
import com.battleship.fleetcommand.core.testing.GameBuilder
import com.battleship.fleetcommand.core.testing.MainDispatcherRule
import com.battleship.fleetcommand.core.ui.haptic.HapticEvent
import com.battleship.fleetcommand.core.ui.haptic.HapticManager
import com.battleship.fleetcommand.core.ui.model.BoardViewState
import com.battleship.fleetcommand.core.ui.model.CellDisplayState
import com.battleship.fleetcommand.core.ui.sound.GameSound
import com.battleship.fleetcommand.core.ui.sound.SoundManager
import com.battleship.fleetcommand.feature.game.battle.BattleViewModel
import com.battleship.fleetcommand.feature.game.battle.BattleViewModel.UiEffect
import com.battleship.fleetcommand.feature.game.battle.BattleViewModel.UiEvent.CellTapped
import com.battleship.fleetcommand.feature.game.battle.BattleViewModel.UiEvent.ResignGame
import com.battleship.fleetcommand.navigation.BattleRoute
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import kotlin.time.Duration.Companion.seconds

// ── Shared with PassAndPlayViewModelTest ──────────────────────────────────────
// Cells are written as indices: row * 10 + column.

internal const val GAME_ID = "game-1"
internal const val SAVED_STATE_ROUTES = "androidx.navigation.SavedStateHandleKt"

/** The two fleets share no cell, so a test notices when the boards are mixed up. */
internal val ROW_FLEET = listOf(
    ShipPlacement(ShipId.CARRIER, Coord(0), Horizontal),
    ShipPlacement(ShipId.BATTLESHIP, Coord(20), Horizontal),
    ShipPlacement(ShipId.CRUISER, Coord(40), Horizontal),
    ShipPlacement(ShipId.SUBMARINE, Coord(60), Horizontal),
    ShipPlacement(ShipId.DESTROYER, Coord(80), Horizontal),
)
internal val ROW_FLEET_CELLS = listOf(0, 1, 2, 3, 4, 20, 21, 22, 23, 40, 41, 42, 60, 61, 62, 80, 81)

internal val COLUMN_FLEET = listOf(
    ShipPlacement(ShipId.CARRIER, Coord(9), Vertical),
    ShipPlacement(ShipId.BATTLESHIP, Coord(7), Vertical),
    ShipPlacement(ShipId.CRUISER, Coord(69), Vertical),
    ShipPlacement(ShipId.SUBMARINE, Coord(67), Vertical),
    ShipPlacement(ShipId.DESTROYER, Coord(85), Vertical),
)
internal val COLUMN_FLEET_CELLS = listOf(9, 19, 29, 39, 49, 7, 17, 27, 37, 69, 79, 89, 67, 77, 87, 85, 95)

/** 17 cells where neither fleet has a ship. */
internal val OPEN_WATER = (50..59) + (10..16)

/** A turn that never ends fails after 10 seconds instead of a minute. */
internal fun battleTest(body: suspend TestScope.() -> Unit) = runTest(timeout = 10.seconds, testBody = body)

internal fun BoardViewState.cellsThatAre(state: CellDisplayState): Set<Int> =
    cells.filter { it.state == state }.map { it.coord.index }.toSet()

/** The battle screen's view model, once its boards are loaded. Needs [SAVED_STATE_ROUTES] mocked. */
internal suspend fun openBattle(repo: FakeGameRepository, sound: SoundManager, haptic: HapticManager): BattleViewModel {
    val handle = SavedStateHandle()
    // toRoute() needs a real android.os.Bundle, which JVM tests lack, so its result is supplied here.
    every { handle.toRoute<BattleRoute>() } returns BattleRoute(GAME_ID)
    val vm = BattleViewModel(handle, repo, GameEngine(), sound, haptic)
    vm.uiState.first { it.myBoard.cells.isNotEmpty() }
    return vm
}

/**
 * Unit tests for [BattleViewModel] in a game against the AI. Pass & Play is in [PassAndPlayViewModelTest].
 *
 * The rules and the boards are real; the saved game is kept in memory. The AI's choice of cell is scripted,
 * because it is random; one test plays the real AI at every difficulty.
 */
@ExtendWith(MainDispatcherRule::class)
class BattleViewModelTest {

    private val repo = FakeGameRepository()
    private val sound = mockk<SoundManager>(relaxed = true)
    private val haptic = mockk<HapticManager>(relaxed = true)
    private lateinit var vm: BattleViewModel

    /** Where the scripted AI fires, in order: only water unless a test says otherwise. */
    private val aiTargets = ArrayDeque(OPEN_WATER)

    /** What the AI saw of my board before each shot, and what it was told and saw after it. */
    private val aiLog = mutableListOf<String>()

    private val scriptedAi = object : AiStrategy {
        override fun selectShot(opponentBoard: Board): Coord {
            aiLog += "sees ${opponentBoard.known()}"
            return Coord(aiTargets.removeFirst())
        }
        override fun onShotResult(coord: Coord, result: FireResult, sunkShipId: ShipId?, opponentBoard: Board) {
            aiLog += "${coord.index} $result $sunkShipId, sees ${opponentBoard.known()}"
        }
        override fun reset() = Unit
    }

    private fun Board.known() = (0..99).associateWith { cellAt(Coord(it)) }.filterValues { it != CellState.Water }

    @BeforeEach
    fun setUp() {
        mockkStatic(SAVED_STATE_ROUTES)
        mockkObject(AiStrategyFactory)
        every { AiStrategyFactory.create(any()) } returns scriptedAi
    }

    @AfterEach
    fun tearDown() {
        vm.viewModelScope.cancel()
        unmockkAll()
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** My fleet lies in rows; the enemy's stands in columns. */
    private suspend fun startBattle(
        enemyFleet: List<ShipPlacement>? = COLUMN_FLEET,
        difficulty: Difficulty = Difficulty.MEDIUM,
    ) {
        repo.createGame(GameBuilder().withId(GAME_ID).withMode(GameMode.AI).withDifficulty(difficulty).build())
        repo.saveBoardState(GAME_ID, PlayerSlot.ONE, ROW_FLEET)
        if (enemyFleet != null) repo.saveBoardState(GAME_ID, PlayerSlot.TWO, enemyFleet)
        vm = openBattle(repo, sound, haptic)
    }

    /** Fires at each cell in turn, waiting for the AI's answer every time. */
    private suspend fun fire(cells: List<Int>) = cells.forEach { cell ->
        val before = vm.uiState.value.shotCount
        vm.onEvent(CellTapped(Coord(cell)))
        vm.uiState.first { it.shotCount == before + 1 && it.isMyTurn }
    }

    private suspend fun fire(vararg cells: Int) = fire(cells.toList())

    private suspend fun shotsBy(slot: PlayerSlot) =
        repo.getShots(GAME_ID).filter { it.firedBy == slot }.map { it.coord.index }

    // ── Starting ──────────────────────────────────────────────────────────────

    @Test
    fun `my fleet is shown and the enemy fleet stays hidden`() = battleTest {
        startBattle()

        val state = vm.uiState.value
        assertEquals(ROW_FLEET_CELLS.toSet(), state.myBoard.cellsThatAre(CellDisplayState.SHIP))
        assertEquals(100, state.opponentBoard.cellsThatAre(CellDisplayState.WATER).size)
        assertTrue(state.opponentBoard.cells.all { it.shipId == null }, "the enemy board must not reveal any ship")
    }

    @Test
    fun `when the enemy has no fleet yet, a legal one is placed, saved and played against`() = battleTest {
        startBattle(enemyFleet = null)

        val saved = repo.getBoardState(GAME_ID, PlayerSlot.TWO).orEmpty()
        assertEquals(5, saved.map { it.shipId }.distinct().size)
        assertEquals(17, saved.flatMap { it.occupiedCoords() }.filter { it.isValid() }.distinct().size,
            "five ships on the board without overlap cover 17 cells")

        val carrier = saved.first { it.shipId == ShipId.CARRIER }.headCoord.index
        fire(carrier)
        assertEquals(setOf(carrier), vm.uiState.value.opponentBoard.cellsThatAre(CellDisplayState.HIT))
    }

    @Test
    fun `the AI plays at the difficulty chosen for the game`() = battleTest {
        startBattle(difficulty = Difficulty.HARD)

        verify(exactly = 1) { AiStrategyFactory.create(Difficulty.HARD) }
    }

    // ── My shots ──────────────────────────────────────────────────────────────

    @Test
    fun `a miss is marked and counts as a shot but not as a hit`() = battleTest {
        startBattle()

        vm.uiEffect.test {
            fire(50)
            assertEquals(UiEffect.ShowMissAnimation(Coord(50)), awaitItem())
        }

        val state = vm.uiState.value
        assertEquals(setOf(50), state.opponentBoard.cellsThatAre(CellDisplayState.MISS))
        assertEquals(1, state.shotCount)
        assertEquals(0, state.hitCount)
        verify(exactly = 1) { sound.play(GameSound.FIRE_CANNON) }
        verify(exactly = 1) { sound.play(GameSound.MISS_SPLASH) }
        verify(exactly = 1) { haptic.perform(HapticEvent.MISS) }
    }

    @Test
    fun `a hit is marked and counted`() = battleTest {
        startBattle()

        vm.uiEffect.test {
            fire(85)
            assertEquals(UiEffect.ShowHitAnimation(Coord(85)), awaitItem())
        }

        val state = vm.uiState.value
        assertEquals(setOf(85), state.opponentBoard.cellsThatAre(CellDisplayState.HIT))
        assertEquals(1, state.shotCount)
        assertEquals(1, state.hitCount)
        verify(exactly = 1) { sound.play(GameSound.FIRE_CANNON) }
        verify(exactly = 1) { sound.play(GameSound.HIT_EXPLOSION) }
        verify(exactly = 1) { haptic.perform(HapticEvent.HIT) }
    }

    @Test
    fun `the last hit on a ship marks the whole ship as sunk`() = battleTest {
        startBattle()

        vm.uiEffect.test {
            fire(85, 95)
            assertEquals(UiEffect.ShowHitAnimation(Coord(85)), awaitItem())
            assertEquals(UiEffect.ShowSunkAnimation(Coord(95), ShipId.DESTROYER), awaitItem())
        }

        val board = vm.uiState.value.opponentBoard
        assertEquals(setOf(85, 95), board.cellsThatAre(CellDisplayState.SUNK))
        assertEquals(emptySet<Int>(), board.cellsThatAre(CellDisplayState.HIT))
        verify(exactly = 2) { sound.play(GameSound.FIRE_CANNON) }
        verify(exactly = 1) { sound.play(GameSound.SHIP_SUNK) }
        verify(exactly = 1) { haptic.perform(HapticEvent.SHIP_SUNK) }
    }

    @Test
    fun `my shot is shown at once, before the AI answers`() = battleTest {
        startBattle()

        vm.onEvent(CellTapped(Coord(85)))
        val state = vm.uiState.first { it.isAiThinking }

        assertEquals(setOf(85), state.opponentBoard.cellsThatAre(CellDisplayState.HIT))
    }

    @Test
    fun `tapping two cells quickly fires only one shot`() = battleTest {
        startBattle()

        vm.onEvent(CellTapped(Coord(50)))
        vm.onEvent(CellTapped(Coord(51)))
        val state = vm.uiState.first { it.shotCount > 0 && it.isMyTurn }

        assertEquals(1, state.shotCount)
        assertEquals(listOf(50), shotsBy(PlayerSlot.ONE))
    }

    @Test
    fun `tapping while the AI is thinking does nothing`() = battleTest {
        startBattle()

        vm.onEvent(CellTapped(Coord(50)))
        vm.uiState.first { it.isAiThinking }
        vm.onEvent(CellTapped(Coord(51)))
        val state = vm.uiState.first { it.isMyTurn }

        assertEquals(1, state.shotCount)
        assertEquals(listOf(50), shotsBy(PlayerSlot.ONE))
        assertFalse(state.isAiThinking, "it is my turn again")
    }

    @Test
    fun `firing at the same cell again costs no turn`() = battleTest {
        startBattle()
        fire(50)

        vm.onEvent(CellTapped(Coord(50)))
        advanceUntilIdle()

        assertTrue(vm.uiState.value.isMyTurn)
        assertEquals(1, vm.uiState.value.shotCount)
    }

    // ── The AI's shots ────────────────────────────────────────────────────────

    @Test
    fun `my board shows where the AI missed, hit and sank`() = battleTest {
        aiTargets.addAll(0, listOf(50, 40, 80, 81)) // water, cruiser, then the whole destroyer
        startBattle()

        fire(50, 51, 52, 53)

        val state = vm.uiState.value
        assertEquals(4, state.aiShotCount)
        assertEquals(setOf(50), state.myBoard.cellsThatAre(CellDisplayState.MISS))
        assertEquals(setOf(40), state.myBoard.cellsThatAre(CellDisplayState.HIT))
        assertEquals(setOf(80, 81), state.myBoard.cellsThatAre(CellDisplayState.SUNK))
    }

    @Test
    fun `the AI learns what its own shots did and sees nothing else of my board`() = battleTest {
        aiTargets.addAll(0, listOf(50, 80, 81))
        startBattle()

        fire(50, 51, 52)

        val sunk = "Sunk(shipId=DESTROYER)"
        assertEquals(
            listOf(
                "sees {}", "50 MISS null, sees {50=Miss}",
                "sees {50=Miss}", "80 HIT null, sees {50=Miss, 80=Hit}",
                "sees {50=Miss, 80=Hit}", "81 SUNK DESTROYER, sees {50=Miss, 80=$sunk, 81=$sunk}",
            ),
            aiLog,
        )
    }

    @Test
    fun `at every difficulty the real AI fires at a new cell each turn`() = battleTest {
        unmockkObject(AiStrategyFactory)

        for (difficulty in Difficulty.entries) {
            repo.reset()
            startBattle(difficulty = difficulty)
            fire(OPEN_WATER.take(16)) // one shot short of sinking my 17 cells, so the AI cannot win yet

            val aiShots = shotsBy(PlayerSlot.TWO)
            assertEquals(16, aiShots.filter { it in 0..99 }.distinct().size, "$difficulty fired at $aiShots")
            val board = vm.uiState.value.myBoard
            assertEquals(
                aiShots.filter { it in ROW_FLEET_CELLS }.toSet(),
                board.cellsThatAre(CellDisplayState.HIT) + board.cellsThatAre(CellDisplayState.SUNK),
            )
        }
    }

    // ── Saving and ending ─────────────────────────────────────────────────────

    @Test
    fun `every shot is saved in order with who fired it and what it did`() = battleTest {
        aiTargets.addAll(0, listOf(80, 50))
        startBattle()

        fire(85, 95)

        assertEquals(
            listOf("0 ONE 85 HIT", "1 TWO 80 HIT", "2 ONE 95 SUNK", "3 TWO 50 MISS"),
            repo.getShots(GAME_ID).map { "${it.shotIndex} ${it.firedBy} ${it.coord.index} ${it.result}" },
        )
    }

    @Test
    fun `sinking the whole enemy fleet wins, and the AI gets no further shot`() = battleTest {
        startBattle()
        fire(COLUMN_FLEET_CELLS.dropLast(1))

        vm.uiEffect.test {
            vm.onEvent(CellTapped(Coord(COLUMN_FLEET_CELLS.last())))
            assertTrue(awaitItem() is UiEffect.ShowSunkAnimation)
            assertEquals(GAME_ID, (awaitItem() as UiEffect.NavigateToGameOver).gameId)
        }
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(PlayerSlot.ONE, repo.getGame(GAME_ID)?.winner)
        assertEquals(COLUMN_FLEET_CELLS.toSet(), state.opponentBoard.cellsThatAre(CellDisplayState.SUNK))
        assertEquals(16, state.aiShotCount)
        assertFalse(state.isAiThinking)
        verify(exactly = 1) { sound.play(GameSound.VICTORY) }
        verify(exactly = 1) { haptic.perform(HapticEvent.VICTORY) }
    }

    @Test
    fun `losing the whole fleet loses the game`() = battleTest {
        aiTargets.clear()
        aiTargets.addAll(ROW_FLEET_CELLS)
        startBattle()
        fire(OPEN_WATER.take(16))

        vm.uiEffect.test {
            vm.onEvent(CellTapped(Coord(OPEN_WATER[16])))
            assertEquals(UiEffect.ShowMissAnimation(Coord(OPEN_WATER[16])), awaitItem())
            assertEquals(UiEffect.NavigateToGameOver(GAME_ID, winner = "AI"), awaitItem())
        }

        assertEquals(PlayerSlot.TWO, repo.getGame(GAME_ID)?.winner)
        assertFalse(vm.uiState.value.isMyTurn, "the game is over, so I must not be able to fire")
        assertEquals(ROW_FLEET_CELLS.toSet(), vm.uiState.value.myBoard.cellsThatAre(CellDisplayState.SUNK))
        verify(exactly = 1) { sound.play(GameSound.DEFEAT) }
        verify(exactly = 1) { haptic.perform(HapticEvent.DEFEAT) }
    }

    @Test
    fun `resigning asks for confirmation first`() = battleTest {
        startBattle()

        vm.uiEffect.test {
            vm.onEvent(ResignGame)
            assertEquals(UiEffect.ShowResignDialog, awaitItem())
        }
    }
}
