package org.mage.test.cards.mana;

import mage.constants.PhaseStep;
import mage.constants.Zone;
import org.junit.Test;
import org.mage.test.serverside.base.CardTestPlayerBase;

/**
 * The playable list has to count lands that make two mana for what they make, and only for what that mana can pay.
 * From Magic Steve's night bench, 2026-12-30.
 */
public class MultiManaLandsPlayableTest extends CardTestPlayerBase {

    private static final String LABYRINTH = "Ugin's Labyrinth";
    private static final String TEMPLE = "Eldrazi Temple";
    private static final String SEER = "Thought-Knot Seer"; // {3}{C}, Eldrazi
    private static final String DEVOURER = "Devourer of Destiny"; // {5}{C}{C}, Eldrazi

    private void playLabyrinthExiling(String card) {
        addCard(Zone.HAND, playerA, LABYRINTH);
        addCard(Zone.HAND, playerA, card);
        playLand(1, PhaseStep.PRECOMBAT_MAIN, playerA, LABYRINTH);
        setChoice(playerA, card);
        waitStackResolved(1, PhaseStep.PRECOMBAT_MAIN);
    }

    private void playable(String what, String spell, boolean expected) {
        checkPlayableAbility(what, 1, PhaseStep.PRECOMBAT_MAIN, playerA, "Cast " + spell, expected);
        setStopAt(1, PhaseStep.BEGIN_COMBAT);
        execute();
    }

    @Test
    public void labyrinthWithACardExiledMakesTwo() {
        addCard(Zone.HAND, playerA, "Talisman of Dominance"); // {2}
        playLabyrinthExiling("Ulamog, the Ceaseless Hunger");
        playable("Talisman off a loaded Labyrinth", "Talisman of Dominance", true);
    }

    @Test
    public void emptyLabyrinthMakesOne() {
        addCard(Zone.HAND, playerA, "Talisman of Dominance");
        addCard(Zone.BATTLEFIELD, playerA, LABYRINTH);
        playable("Talisman off an empty Labyrinth", "Talisman of Dominance", false);
    }

    @Test
    public void labyrinthAndTemplePayForSeer() {
        addCard(Zone.HAND, playerA, SEER);
        addCard(Zone.BATTLEFIELD, playerA, TEMPLE);
        playLabyrinthExiling("Ulamog, the Ceaseless Hunger");
        playable("Seer off loaded Labyrinth and Temple", SEER, true);
    }

    @Test
    public void templeAndWastesPayForSeer() {
        addCard(Zone.HAND, playerA, SEER);
        addCard(Zone.BATTLEFIELD, playerA, TEMPLE);
        addCard(Zone.BATTLEFIELD, playerA, "Wastes", 2);
        playable("Seer off Temple and two Wastes", SEER, true);
    }

    @Test
    public void twoTemplesPayForSeer() {
        addCard(Zone.HAND, playerA, SEER);
        addCard(Zone.BATTLEFIELD, playerA, TEMPLE, 2);
        playable("Seer off two Temples", SEER, true);
    }

    @Test
    public void twoTemplesDoNotPayForKarn() {
        addCard(Zone.HAND, playerA, "Karn, the Great Creator"); // {4}
        addCard(Zone.BATTLEFIELD, playerA, TEMPLE, 2);
        playable("Karn off two Temples", "Karn, the Great Creator", false);
    }

    @Test
    public void twoTemplesAndTwoWastesPayForKarn() {
        addCard(Zone.HAND, playerA, "Karn, the Great Creator");
        addCard(Zone.BATTLEFIELD, playerA, TEMPLE, 2);
        addCard(Zone.BATTLEFIELD, playerA, "Wastes", 2);
        playable("Karn off four sources", "Karn, the Great Creator", true);
    }

    /** The night bench hand, 2026-12-30_09-20-47 turn three: exactly seven. */
    @Test
    public void labyrinthsTempleAndTalismanPayForDevourer() {
        addCard(Zone.HAND, playerA, DEVOURER);
        addCard(Zone.BATTLEFIELD, playerA, TEMPLE);
        addCard(Zone.BATTLEFIELD, playerA, "Talisman of Dominance");
        addCard(Zone.BATTLEFIELD, playerA, "Wastes", 2);
        playLabyrinthExiling("Ulamog, the Ceaseless Hunger");
        playable("Devourer off a loaded Labyrinth, Temple, Talisman and two Wastes", DEVOURER, true);
    }

    @Test
    public void loadedLabyrinthMakesTwoOnLaterTurns() {
        addCard(Zone.HAND, playerA, "Talisman of Dominance");
        playLabyrinthExiling("Ulamog, the Ceaseless Hunger");
        checkPlayableAbility("Talisman next turn", 3, PhaseStep.PRECOMBAT_MAIN, playerA, "Cast Talisman of Dominance", true);
        setStopAt(3, PhaseStep.BEGIN_COMBAT);
        execute();
    }

    @Test
    public void templeAndTalismanPayForDevourer() {
        addCard(Zone.HAND, playerA, DEVOURER);
        addCard(Zone.BATTLEFIELD, playerA, TEMPLE);
        addCard(Zone.BATTLEFIELD, playerA, "Talisman of Dominance");
        addCard(Zone.BATTLEFIELD, playerA, "Wastes", 4);
        playable("Devourer off seven mana", DEVOURER, true);
    }

    @Test
    public void spawnPayForDevourer() {
        addCard(Zone.HAND, playerA, DEVOURER);
        addCard(Zone.HAND, playerA, "Skittering Invasion"); // five Spawn
        addCard(Zone.BATTLEFIELD, playerA, "Wastes", 7 + 2);
        castSpell(1, PhaseStep.PRECOMBAT_MAIN, playerA, "Skittering Invasion");
        waitStackResolved(1, PhaseStep.PRECOMBAT_MAIN);
        // Two Wastes and five Spawn; float the two Wastes first.
        activateManaAbility(1, PhaseStep.PRECOMBAT_MAIN, playerA, "{T}: Add {C}", 2);
        playable("Devourer off floating mana and Spawn", DEVOURER, true);
    }
}
