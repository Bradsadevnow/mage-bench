package mage.client.bridge.processor;

import java.util.List;
import java.util.Set;
import mage.client.bridge.processor.ManaPaymentSolver.Color;
import mage.client.bridge.processor.ManaPaymentSolver.Source;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class CommanderColorsTest {
    private static final String TOWER = "{T}: Add one mana of any color in your commander's color identity.";
    private static final Set<Color> SULTAI = Set.of(Color.U, Color.B, Color.G);

    private static List<Source> lands(Set<Color> identity) {
        return List.of(
            new Source("cascade", List.of("{T}: Add {G}.", "{T}: Add {U}."), false),
            new Source("tower", List.of(CommanderColors.named(TOWER, identity)), false),
            new Source("catacombs", List.of("{1}, {T}: Add {U}{B}."), false));
    }

    /** Table bb07, turn 18: Cultivate was payable, and was tapped land by land and cancelled. */
    @Test
    void paysCultivateThroughCommandTowerAndAFilterLand() {
        var steps = ManaPaymentSolver.plan("{2}{G}", lands(SULTAI), List.of(), Set.of());
        assertNotNull(steps);
        assertEquals(Set.of("cascade", "catacombs"), Set.copyOf(steps.stream().map(ManaPaymentSolver.Step::sourceId).toList()));
        assertEquals("tower", steps.stream().filter(s -> s.feeder() != null).findFirst().orElseThrow().feeder().sourceId());
        assertNull(ManaPaymentSolver.plan("{2}{G}", lands(Set.of()), List.of(), Set.of()), "unknown colors: as before");
    }

    @Test
    void neverMakesAColorOutsideTheIdentity() {
        var tower = List.of(new Source("tower", List.of(CommanderColors.named(TOWER, SULTAI)), false));
        assertEquals(Color.B, ManaPaymentSolver.next("{B}", tower, List.of(), Set.of()).color());
        assertNull(ManaPaymentSolver.next("{R}", tower, List.of(), Set.of()));
    }

    @Test
    void readsTheIdentityFromCostAndRulesButNotReminderText() {
        assertEquals(SULTAI, CommanderColors.identity("{1}{B}{G}{U}", List.of("Flying")));
        assertEquals(Set.of(Color.W, Color.B), CommanderColors.identity("{2}{W/B}", List.of("Extort (You may pay {R}.)", "{C}: Untap this.")));
        assertEquals(Set.of(), CommanderColors.identity("{10}", List.of()));
    }
}
