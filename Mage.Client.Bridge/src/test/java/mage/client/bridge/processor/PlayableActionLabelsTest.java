package mage.client.bridge.processor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    void aPartOfACardInViewIsNotOfferedAgain() {
        var parts = new LinkedHashMap<String, List<String>>();
        parts.put("l132", List.of("Cast Boom"));
        parts.put("l133", List.of("Cast Boom"));
        parts.put("l134", List.of("Cast Bust"));
        assertEquals(Set.of("l132", "l133", "l134"), PlayableActionLabels.repeatedParts(parts,
            List.of(List.of("Cast Boom"), List.of("Cast Boom", "Cast Bust"))));
        assertEquals(Set.of("l23"), PlayableActionLabels.repeatedParts(Map.of("l23", List.of("Cast Stomp")),
            List.of(List.of("Cast Bonecrusher Giant", "Cast Stomp"))));
    }

    @Test
    void aCardThatIsNotInViewKeepsItsChoice() {
        var unseen = new LinkedHashMap<String, List<String>>();
        unseen.put("l1", List.of("Cast Fable of the Mirror-Breaker"));
        unseen.put("l2", List.of("Cast Fable of the Mirror-Breaker"));
        unseen.put("l3", List.of("Cast Tamiyo, Inquisitive Student"));
        unseen.put("l4", List.of());
        assertEquals(Set.of("l1"), PlayableActionLabels.repeatedParts(unseen,
            List.of(List.of("Cast Fable of the Mirror-Breaker"))));
    }

    @Test
    void manaAbilitiesAreRemovedWithoutLosingOtherActions() {
        assertEquals(List.of("Cast Gravecrawler"), PlayableActionLabels.nonMana(
            List.of("Add mana", "Cast Gravecrawler"), List.of("Add mana")));
        assertEquals("activate", PlayableActionLabels.action(List.of(), false, true));
    }
}
