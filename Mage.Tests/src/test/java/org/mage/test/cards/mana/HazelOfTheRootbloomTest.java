package org.mage.test.cards.mana;

import mage.constants.PhaseStep;
import mage.constants.Zone;
import org.junit.Test;
import org.mage.test.serverside.base.CardTestPlayerBase;

/**
 * Hazel's mana counts when the game works out what is castable. It counted as none, so with the lands tapped a seven
 * mana spell was never offered (Magic Steve, pod of 2026-12-30).
 */
public class HazelOfTheRootbloomTest extends CardTestPlayerBase {

    private static final String HAZEL = "Hazel of the Rootbloom";
    private static final String SPELL = "Craw Wurm"; // {4}{G}{G}

    private void squirrels(int howMany) {
        addCard(Zone.BATTLEFIELD, playerA, HAZEL);
        addCard(Zone.BATTLEFIELD, playerA, "Forest", 3);
        addCard(Zone.HAND, playerA, "Acorn Harvest"); // {3}{G}: two Squirrels
        addCard(Zone.HAND, playerA, SPELL);
        if (howMany > 0) {
            addCard(Zone.BATTLEFIELD, playerA, "Forest", 1);
            castSpell(1, PhaseStep.PRECOMBAT_MAIN, playerA, "Acorn Harvest");
        }
    }

    private void playable(int turn, boolean expected) {
        checkPlayableAbility("wurm", turn, PhaseStep.PRECOMBAT_MAIN, playerA, "Cast " + SPELL, expected);
        setStopAt(turn, PhaseStep.BEGIN_COMBAT);
        execute();
    }

    @Test
    public void tokensCountAsMana() {
        squirrels(2);
        playable(3, true); // four Forests and at least two tokens
    }

    @Test
    public void withoutTokensSheMakesNothing() {
        squirrels(0);
        playable(1, false);
    }
}
