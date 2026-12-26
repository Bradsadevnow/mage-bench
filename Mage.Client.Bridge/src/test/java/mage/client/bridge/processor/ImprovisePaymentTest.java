package mage.client.bridge.processor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import mage.client.bridge.processor.ImprovisePayment.Artifact;
import mage.client.bridge.processor.ImprovisePayment.Plan;
import mage.client.bridge.processor.ManaPaymentSolver.Color;
import mage.client.bridge.processor.ManaPaymentSolver.Source;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImprovisePaymentTest {
    private static final Set<Color> TYPES = Set.of(Color.U, Color.R);

    private static Source source(String id, String... abilities) {
        return new Source(id, List.of(abilities), false);
    }

    private static Artifact thing(String id) {
        return new Artifact(id, false, false);
    }

    private static Plan plan(String owed, List<Source> sources, Artifact... artifacts) {
        return ImprovisePayment.next(owed, sources, List.of(artifacts), List.of(), TYPES);
    }

    private static final Source ISLAND = source("island", "{T}: Add {U}.");
    private static final Source ISLAND2 = source("island2", "{T}: Add {U}.");
    private static final Source TREASURE = source("treasure", "{T}, Sacrifice {this}: Add one mana of any color.");

    @Test
    void kappaCannoneerFromTwoIslandsAndFourArtifacts() {
        // Game 2026-12-26_15-02-09 #105: {5}{U} with these on the board was cancelled at "Pay {3}".
        Artifact[] board = {thing("clue"), thing("ee1"), thing("ee2"), new Artifact("amber", false, true)};
        var lands = new ArrayList<>(List.of(ISLAND, ISLAND2));
        for (String owed : List.of("{5}{U}", "{5}")) {
            Plan step = plan(owed, lands, board);
            assertNotNull(step.step(), owed);
            lands.removeIf(s -> s.id().equals(step.step().sourceId()));
        }
        assertEquals(List.of("clue", "ee1", "ee2", "amber"), plan("{4}", lands, board).artifacts());
    }

    @Test
    void landsStayUntappedWhenArtifactsCoverTheGeneric() {
        Artifact[] five = {thing("a"), thing("b"), thing("c"), thing("d"), thing("e")};
        assertNotNull(plan("{5}{U}", List.of(ISLAND, ISLAND2), five).step());
        assertEquals(5, plan("{5}", List.of(ISLAND2), five).artifacts().size());
    }

    @Test
    void nothingIsTappedWhenItCannotBePaid() {
        assertNull(plan("{5}{U}", List.of(ISLAND), thing("a"), thing("b")));
        assertNull(plan("{2}{U}", List.of(), thing("a"), thing("b"), thing("c")), "improvise pays generic only");
        assertNull(plan("{U}", List.of(ISLAND), thing("a")), "nothing for improvise to pay");
        assertNull(plan("{X}{U}", List.of(ISLAND), thing("a")));
    }

    @Test
    void creaturesAreTappedLastAndOnlyIfNeeded() {
        Artifact body = new Artifact("body", true, false);
        assertEquals(List.of("a", "b"), plan("{2}", List.of(), body, thing("a"), thing("b")).artifacts());
        assertEquals(List.of("a", "body"), plan("{2}", List.of(), body, thing("a")).artifacts());
        assertNotNull(plan("{2}", List.of(ISLAND), body, thing("a")).step(), "a land before a creature");
    }

    @Test
    void aTreasureIsTappedNotSacrificedUnlessItsColorIsNeeded() {
        assertEquals(List.of("a", "treasure"), plan("{2}", List.of(TREASURE), thing("treasure"), thing("a")).artifacts());
        Plan color = plan("{1}{U}", List.of(TREASURE), thing("treasure"), thing("a"));
        assertEquals("treasure", color.step().sourceId());
        assertEquals(Color.U, color.step().color());
    }

    @Test
    void readsTheKeywordOnly() {
        assertTrue(ImprovisePayment.has(List.of("Flying", "improvise <i>(Your artifacts can help cast this spell.)</i>")));
        assertFalse(ImprovisePayment.has(List.of("Noncreature spells you cast have improvise.")));
        assertFalse(ImprovisePayment.has(null));
    }
}
