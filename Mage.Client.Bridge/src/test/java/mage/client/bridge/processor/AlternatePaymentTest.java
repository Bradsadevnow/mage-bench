package mage.client.bridge.processor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import mage.client.bridge.processor.AlternatePayment.Helper;
import mage.client.bridge.processor.AlternatePayment.Kind;
import mage.client.bridge.processor.AlternatePayment.Plan;
import mage.client.bridge.processor.ManaPaymentSolver.Color;
import mage.client.bridge.processor.ManaPaymentSolver.Source;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AlternatePaymentTest {
    private static final Set<Color> TYPES = Set.of(Color.U, Color.R);

    private static Source source(String id, String... abilities) {
        return new Source(id, List.of(abilities), false);
    }

    private static Helper thing(String id) {
        return new Helper(id, false, 0);
    }

    private static Plan plan(String owed, List<Source> sources, Helper... artifacts) {
        return AlternatePayment.next(Kind.IMPROVISE, owed, sources, List.of(artifacts), List.of(), TYPES);
    }

    private static final Source ISLAND = source("island", "{T}: Add {U}.");
    private static final Source ISLAND2 = source("island2", "{T}: Add {U}.");
    private static final Source TREASURE = source("treasure", "{T}, Sacrifice {this}: Add one mana of any color.");

    @Test
    void kappaCannoneerFromTwoIslandsAndFourArtifacts() {
        // Game 2026-12-26_15-02-09 #105: {5}{U} with these on the board was cancelled at "Pay {3}".
        Helper[] board = {thing("clue"), thing("ee1"), thing("ee2"), new Helper("amber", false, 1)};
        var lands = new ArrayList<>(List.of(ISLAND, ISLAND2));
        for (String owed : List.of("{5}{U}", "{5}")) {
            Plan step = plan(owed, lands, board);
            assertNotNull(step.step(), owed);
            lands.removeIf(s -> s.id().equals(step.step().sourceId()));
        }
        assertEquals(List.of("clue", "ee1", "ee2", "amber"), plan("{4}", lands, board).give());
    }

    @Test
    void landsStayUntappedWhenArtifactsCoverTheGeneric() {
        Helper[] five = {thing("a"), thing("b"), thing("c"), thing("d"), thing("e")};
        assertNotNull(plan("{5}{U}", List.of(ISLAND, ISLAND2), five).step());
        assertEquals(5, plan("{5}", List.of(ISLAND2), five).give().size());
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
        Helper body = new Helper("body", true, 0);
        assertEquals(List.of("a", "b"), plan("{2}", List.of(), body, thing("a"), thing("b")).give());
        assertEquals(List.of("a", "body"), plan("{2}", List.of(), body, thing("a")).give());
        assertNotNull(plan("{2}", List.of(ISLAND), body, thing("a")).step(), "a land before a creature");
    }

    @Test
    void aTreasureIsTappedNotSacrificedUnlessItsColorIsNeeded() {
        assertEquals(List.of("a", "treasure"), plan("{2}", List.of(TREASURE), thing("treasure"), thing("a")).give());
        Plan color = plan("{1}{U}", List.of(TREASURE), thing("treasure"), thing("a"));
        assertEquals("treasure", color.step().sourceId());
        assertEquals(Color.U, color.step().color());
    }

    private static Helper body(String id, int power, Color... colors) {
        return new Helper(id, false, power, Set.of(colors));
    }

    private static Plan convoke(String owed, List<Source> sources, Helper... creatures) {
        return AlternatePayment.next(Kind.CONVOKE, owed, sources, List.of(creatures), List.of(), TYPES);
    }

    private static final Source MOUNTAIN = source("mountain", "{T}: Add {R}.");

    @Test
    void convokeTapsLandsFirstAndThenTheWeakestCreature() {
        Helper[] bodies = {body("big", 5, Color.R), body("small", 1, Color.R)};
        Plan first = convoke("{1}{R}", List.of(MOUNTAIN), bodies);
        assertEquals("mountain", first.step().sourceId());
        Plan then = convoke("{1}", List.of(), bodies);
        assertNull(then.step());
        assertEquals(List.of("small"), then.give());
    }

    @Test
    void convokePaysAColorOnlyWithThatColor() {
        assertNull(convoke("{R}", List.of(), body("elf", 1, Color.G)));
        assertNull(convoke("{C}", List.of(), body("elf", 1, Color.G)));
        assertEquals(List.of("elf"), convoke("{1}", List.of(), body("elf", 1, Color.G)).give());
        // The two-color creature has to pay the color the other one can't.
        Plan plan = convoke("{R}{G}", List.of(), body("both", 1, Color.R, Color.G), body("green", 2, Color.G));
        assertTrue(plan.give().equals(List.of("both")) ? plan.color() == Color.R : plan.color() == Color.G);
    }

    @Test
    void aCreatureThatMakesManaIsUsedOnce() {
        Source elf = new Source("elf", List.of("{T}: Add {G}."), true);
        assertNull(convoke("{1}{G}", List.of(elf), body("elf", 1, Color.G)));
        assertEquals("elf", convoke("{1}{G}", List.of(elf), body("elf", 1, Color.G), body("wolf", 2, Color.G)).step().sourceId());
    }

    @Test
    void delveExilesFirstAndKeepsWhatHeCanStillUse() {
        Helper flashback = new Helper("flashback", true, 0);
        List<Helper> yard = List.of(flashback, new Helper("creature", false, 3), new Helper("land", false, 1));
        assertEquals(List.of("land", "creature"), AlternatePayment.next(Kind.DELVE, "{2}", List.of(ISLAND), yard, List.of(), TYPES).give());
        assertEquals("island", AlternatePayment.next(Kind.DELVE, "{3}", List.of(ISLAND), yard, List.of(), TYPES).step().sourceId(), "a land before the flashback card");
        assertEquals(3, AlternatePayment.next(Kind.DELVE, "{3}", List.of(), yard, List.of(), TYPES).give().size());
        assertTrue(AlternatePayment.usableFromGraveyard(List.of("Flashback {2}{U} <i>(You may cast this)</i>")));
        assertFalse(AlternatePayment.usableFromGraveyard(List.of("Return target creature card from your graveyard to your hand.")));
    }

    @Test
    void readsTheKeywordOnly() {
        assertEquals(Kind.IMPROVISE, AlternatePayment.of(List.of("Flying", "improvise <i>(Your artifacts can help cast this spell.)</i>")));
        assertEquals(Kind.CONVOKE, AlternatePayment.of(List.of("Convoke <i>(Your creatures can help cast this spell.)</i>")));
        assertEquals(Kind.DELVE, AlternatePayment.of(List.of("Delve <i>(Each card you exile...)</i>")));
        assertNull(AlternatePayment.of(List.of("Noncreature spells you cast have improvise.")));
        assertNull(AlternatePayment.of(null));
    }
}
