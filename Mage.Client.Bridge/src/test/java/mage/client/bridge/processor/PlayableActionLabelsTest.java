package mage.client.bridge.processor;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class PlayableActionLabelsTest {
    @Test
    void handCyclingIsAnActivationAndMixedAbilitiesStayExplicit() {
        assertEquals("activate", PlayableActionLabels.action(List.of("Cycling-Pay 2 life"), false, false));
        assertEquals("activate", PlayableActionLabels.action(List.of("Cast Street Wraith", "Cycling-Pay 2 life"), false, false));
    }

    @Test
    void graveyardCastingAndLandBackFacesUseTheOfferedAbility() {
        assertEquals("cast", PlayableActionLabels.action(List.of("Cast Gravecrawler"), false, true));
        assertEquals("land", PlayableActionLabels.action(List.of("Play Boggart Bog"), false, false));
    }

    @Test
    void manaAbilitiesAreRemovedWithoutLosingOtherActions() {
        assertEquals(List.of("Cast Gravecrawler"), PlayableActionLabels.nonMana(
            List.of("Add mana", "Cast Gravecrawler"), List.of("Add mana")));
        assertEquals("activate", PlayableActionLabels.action(List.of(), false, true));
    }
}
