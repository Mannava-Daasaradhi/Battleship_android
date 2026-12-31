// FILE: feature/game/src/test/kotlin/com/battleship/fleetcommand/feature/game/PassAndPlayViewModelTest.kt
package com.battleship.fleetcommand.feature.game

import androidx.lifecycle.viewModelScope
import app.cash.turbine.test
import com.battleship.fleetcommand.core.domain.Coord
import com.battleship.fleetcommand.core.domain.model.GameMode
import com.battleship.fleetcommand.core.domain.player.PlayerSlot
import com.battleship.fleetcommand.core.testing.FakeGameRepository
import com.battleship.fleetcommand.core.testing.GameBuilder
import com.battleship.fleetcommand.core.testing.MainDispatcherRule
import com.battleship.fleetcommand.core.ui.model.CellDisplayState
import com.battleship.fleetcommand.feature.game.battle.BattleViewModel
import com.battleship.fleetcommand.feature.game.battle.BattleViewModel.UiEffect
import com.battleship.fleetcommand.feature.game.battle.BattleViewModel.UiEffect.NavigateToPassAndPlayHandOff
import com.battleship.fleetcommand.feature.game.battle.BattleViewModel.UiEvent
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/**
 * Unit tests for Pass & Play: two people taking turns on one phone.
 *
 * PassAndPlayViewModel is an empty shell; the mode runs through [BattleViewModel], so that is what these
 * tests drive. Ada (Player 1) has her ships in rows, Bob (Player 2) in columns. The fleets and the helpers
 * they share with the AI battle are in BattleViewModelTest.kt.
 */
@ExtendWith(MainDispatcherRule::class)
class PassAndPlayViewModelTest {

    private val repo = FakeGameRepository()
    private lateinit var vm: BattleViewModel

    @BeforeEach
    fun setUp() = mockkStatic(SAVED_STATE_ROUTES)

    @AfterEach
    fun tearDown() {
        vm.viewModelScope.cancel()
        unmockkAll()
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private suspend fun startGame() {
        repo.createGame(
            GameBuilder().withId(GAME_ID).withMode(GameMode.LOCAL).withDifficulty(null)
                .withPlayer1Name("Ada").withPlayer2Name("Bob").build()
        )
        repo.saveBoardState(GAME_ID, PlayerSlot.ONE, ROW_FLEET)
        repo.saveBoardState(GAME_ID, PlayerSlot.TWO, COLUMN_FLEET)
        vm = openBattle(repo, sound = mockk(relaxed = true), haptic = mockk(relaxed = true))
    }

    /** The player holding the phone fires. Returns the request to hand the phone over. */
    private suspend fun fire(cell: Int): NavigateToPassAndPlayHandOff {
        lateinit var handOff: NavigateToPassAndPlayHandOff
        vm.uiEffect.test {
            vm.onEvent(UiEvent.CellTapped(Coord(cell)))
            awaitItem() // the shot's own animation
            handOff = awaitItem() as NavigateToPassAndPlayHandOff
        }
        return handOff
    }

    /** What BattleScreen does when the hand-off screen closes. */
    private fun TestScope.resumeAfter(handOff: NavigateToPassAndPlayHandOff) {
        vm.onEvent(if (handOff.isP1Turn) UiEvent.PassAndPlayResumeP1Turn else UiEvent.PassAndPlayResumeP2Turn)
        advanceUntilIdle()
    }

    /** Fires at each cell, with the phone changing hands after every shot. */
    private suspend fun TestScope.takeTurns(vararg cells: Int) = cells.forEach { resumeAfter(fire(it)) }

    private suspend fun savedShots() = repo.getShots(GAME_ID).map { "${it.shotIndex} ${it.firedBy} ${it.coord.index}" }

    // ── Turns ─────────────────────────────────────────────────────────────────

    @Test
    fun `Player 1 starts and sees only their own fleet`() = battleTest {
        startGame()

        val state = vm.uiState.value
        assertTrue(state.isMyTurn)
        assertEquals("Ada" to "Bob", state.myName to state.opponentName)
        assertEquals(ROW_FLEET_CELLS.toSet(), state.myBoard.cellsThatAre(CellDisplayState.SHIP))
        assertEquals(100, state.opponentBoard.cellsThatAre(CellDisplayState.WATER).size)
    }

    @Test
    fun `after one shot the phone goes to the other player`() = battleTest {
        startGame()

        assertEquals(NavigateToPassAndPlayHandOff(GAME_ID, toPlayerName = "Bob", isP1Turn = false), fire(50))

        vm.onEvent(UiEvent.CellTapped(Coord(51))) // still Ada's finger, before Bob has the phone
        advanceUntilIdle()
        assertEquals(1, vm.uiState.value.shotCount)
        assertEquals(listOf("0 ONE 50"), savedShots())
    }

    @Test
    fun `a player sees what their shot did before handing over the phone`() = battleTest {
        startGame()

        fire(85)

        assertEquals(setOf(85), vm.uiState.value.opponentBoard.cellsThatAre(CellDisplayState.HIT))
    }

    @Test
    fun `Player 2 sees their own fleet with Player 1's hit on it, and none of Player 1's ships`() = battleTest {
        startGame()

        takeTurns(85)

        val state = vm.uiState.value
        assertTrue(state.isMyTurn)
        assertEquals("Bob" to "Ada", state.myName to state.opponentName)
        assertEquals(setOf(85), state.myBoard.cellsThatAre(CellDisplayState.HIT))
        assertEquals(COLUMN_FLEET_CELLS.toSet() - 85, state.myBoard.cellsThatAre(CellDisplayState.SHIP))
        assertEquals(100, state.opponentBoard.cellsThatAre(CellDisplayState.WATER).size)
    }

    @Test
    fun `back on Player 1's turn, each player's shots are on the right board`() = battleTest {
        startGame()

        takeTurns(85, 80) // Ada hits Bob's destroyer, Bob hits Ada's

        val state = vm.uiState.value
        assertEquals("Ada" to "Bob", state.myName to state.opponentName)
        assertEquals(setOf(85), state.opponentBoard.cellsThatAre(CellDisplayState.HIT))
        assertEquals(setOf(80), state.myBoard.cellsThatAre(CellDisplayState.HIT))
    }

    @Test
    fun `both players may fire at the same cell, and each shot is saved under its player`() = battleTest {
        startGame()

        takeTurns(50, 50)

        assertEquals(listOf("0 ONE 50", "1 TWO 50"), savedShots())
    }

    @Test
    fun `a player cannot fire again at a cell from an earlier turn`() = battleTest {
        startGame()
        takeTurns(50, 51)

        vm.onEvent(UiEvent.CellTapped(Coord(50)))
        advanceUntilIdle()

        assertEquals(listOf("0 ONE 50", "1 TWO 51"), savedShots())
        assertTrue(vm.uiState.value.isMyTurn, "the turn is not used up")
    }

    // ── Winning ───────────────────────────────────────────────────────────────

    /** The loser gets the phone first; the result screen opens after that hand-off. */
    private suspend fun TestScope.assertWins(lastShot: Int, winner: String, loser: String, slot: PlayerSlot) {
        val handOff = fire(lastShot)
        assertEquals(loser, handOff.toPlayerName)
        assertEquals(slot, repo.getGame(GAME_ID)?.winner)

        vm.uiEffect.test {
            resumeAfter(handOff)
            assertEquals(UiEffect.NavigateToPassAndPlayGameOver(GAME_ID, winner), awaitItem())
        }
    }

    @Test
    fun `Player 1 wins by sinking Player 2's fleet`() = battleTest {
        startGame()
        COLUMN_FLEET_CELLS.dropLast(1).zip(OPEN_WATER).forEach { (ada, bob) -> takeTurns(ada, bob) }

        assertWins(COLUMN_FLEET_CELLS.last(), winner = "Ada", loser = "Bob", slot = PlayerSlot.ONE)
    }

    @Test
    fun `Player 2 wins by sinking Player 1's fleet`() = battleTest {
        startGame()
        OPEN_WATER.zip(ROW_FLEET_CELLS.dropLast(1)).forEach { (ada, bob) -> takeTurns(ada, bob) }
        takeTurns(OPEN_WATER.last())

        assertWins(ROW_FLEET_CELLS.last(), winner = "Bob", loser = "Ada", slot = PlayerSlot.TWO)
    }
}
