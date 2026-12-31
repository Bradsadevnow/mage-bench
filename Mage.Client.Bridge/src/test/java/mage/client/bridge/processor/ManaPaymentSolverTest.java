package mage.client.bridge.processor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import mage.client.bridge.processor.ManaPaymentSolver.Color;
import mage.client.bridge.processor.ManaPaymentSolver.Source;
import mage.client.bridge.processor.ManaPaymentSolver.Step;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManaPaymentSolverTest {
    private static final Set<Color> ALL = Set.of(Color.values());

    private static Source land(String id, String... abilities) {
        return new Source(id, List.of(abilities), false);
    }

    private static Source gate(String id) {
        return land(id, "{T}: Add {C}.", "{W/U}, {T}: Add {W}{W}.", "{W/U}, {T}: Add {W}{U}.", "{W/U}, {T}: Add {U}{U}.");
    }

    private static Source vivid(String id, String basic) {
        return land(id, "{T}: Add {" + basic + "}.", "{T}, Remove a charge counter from Vivid Land: Add one mana of any color.");
    }

    private static Source pool(String id) {
        return land(id, "{T}: Add one mana of any type that a land you control could produce.");
    }

    /** Follows the solver step by step as the bridge does, and checks that the cost ends up paid. */
    private static List<Step> pay(String cost, List<Source> sources) {
        var left = new ArrayList<>(sources);
        var pool = new ArrayList<Color>();
        var steps = new ArrayList<Step>();
        String owed = cost;
        for (int i = 0; i < 20 && !owed.isEmpty(); i++) {
            Step step = ManaPaymentSolver.next(owed, left, pool, ALL);
            assertNotNull(step, "stuck with " + owed + " after " + steps);
            steps.add(step);
            var made = new ArrayList<Color>();
            if (step.sourceId() == null) {
                pool.remove(step.color());
                made.add(step.color());
            } else {
                assertTrue(left.removeIf(s -> s.id().equals(step.sourceId())));
                if (step.ability().feed() != null) {
                    assertNotNull(step.feeder());
                    assertTrue(left.removeIf(s -> s.id().equals(step.feeder().sourceId())), "the feeder is a different, untapped land");
                }
                made.addAll(step.ability().made().isEmpty() ? List.of(step.color()) : step.ability().made());
            }
            for (Color c : made) {
                String next = spend(owed, c);
                if (next == null) {
                    pool.add(c);
                } else {
                    owed = next;
                }
            }
        }
        assertEquals("", owed);
        return steps;
    }

    private static String spend(String owed, Color c) {
        if (owed.contains("{" + c + "}")) {
            return owed.replaceFirst("\\{" + c + "\\}", "");
        }
        var hybrid = java.util.regex.Pattern.compile("\\{(?:" + c + "/.|./" + c + ")\\}").matcher(owed);
        if (hybrid.find()) {
            return hybrid.replaceFirst("");
        }
        var generic = java.util.regex.Pattern.compile("\\{(\\d+)\\}").matcher(owed);
        if (!generic.find()) {
            return null;
        }
        int n = Integer.parseInt(generic.group(1)) - 1;
        return generic.replaceFirst(n == 0 ? "" : "{" + n + "}");
    }

    @Test
    void paysEsperCharmFromVividsInsteadOfGuessingAColor() {
        pay("{W}{U}{B}", List.of(gate("p13"), gate("p38"), pool("p14"), vivid("p15", "U"), vivid("p88", "W")));
    }

    @Test
    void aFilterLandIsFedByAnotherLandOrTappedForColorless() {
        var steps = pay("{U}{U}", List.of(gate("p11"), vivid("p13", "U")));
        assertEquals("p11", steps.get(0).sourceId());
        assertEquals("{W/U}, {T}: Add {U}{U}.", steps.get(0).ability().text());
        assertEquals("p13", steps.get(0).feeder().sourceId());
        assertEquals("{T}: Add {C}.", pay("{1}", List.of(gate("p11"))).get(0).ability().text());
        assertNull(ManaPaymentSolver.next("{U}", List.of(gate("p11")), List.of(), ALL), "a filter land can't feed itself");
        assertNull(ManaPaymentSolver.next("{U}", List.of(gate("p11"), gate("p12")), List.of(), ALL), "nor can two feed each other");
    }

    @Test
    void paysCruelUltimatumFromFilterVividAndPool() {
        pay("{U}{U}{B}{B}{B}{R}{R}", List.of(land("p54", "{T}: Add {C}.", "{R/G}, {T}: Add {R}{R}.", "{R/G}, {T}: Add {R}{G}.", "{R/G}, {T}: Add {G}{G}."),
            gate("p13"), gate("p38"), gate("p95"), vivid("p15", "U"), vivid("p71", "U"), vivid("p16", "G"), vivid("p96", "G"),
            vivid("p88", "W"), vivid("p100", "W"), pool("p14"), pool("p25")));
    }

    @Test
    void keepsCountersLifeAndCreaturesWhenPlainLandsWillDo() {
        Source bird = new Source("p1", List.of("{T}: Add one mana of any color."), true);
        Source koilos = land("p2", "{T}: Add {C}.", "{T}: Add {W}. Caves of Koilos deals 1 damage to you.", "{T}: Add {B}. Caves of Koilos deals 1 damage to you.");
        var ids = pay("{1}{G}", List.of(bird, koilos, vivid("p3", "G"), land("p4", "{T}: Add {G}."))).stream().map(Step::sourceId).toList();
        assertFalse(ids.contains("p1"));
        assertEquals("{T}: Add {C}.", ManaPaymentSolver.next("{1}", List.of(koilos), List.of(), ALL).ability().text());
        assertEquals("p1", ManaPaymentSolver.next("{R}", List.of(bird, koilos), List.of(), ALL).sourceId(), "but uses them when they're needed");
    }

    @Test
    void anAbilityNameXMageCutShortIsReadFromTheCard() {
        var rules = List.of("{this} enters tapped with two charge counters on it.", "{T}: Add {G}.", "{T}, Remove a charge counter from {this}: Add one mana of any color.");
        String cut = "{T}, Remove a charge counter from {this}: Add one...";
        assertNull(ManaPaymentSolver.read(cut, ALL));
        assertEquals(1, ManaPaymentSolver.read(ManaPaymentSolver.whole(cut, rules, "Vivid Grove"), ALL).count());
        assertNotNull(ManaPaymentSolver.read(ManaPaymentSolver.whole(cut.replace("{this}", "Vivid Grove"), rules, "Vivid Grove"), ALL));
        assertEquals(cut, ManaPaymentSolver.whole(cut, List.of("{T}: Add {G}."), "Vivid Grove"), "no match: left unreadable");
        assertTrue(ManaPaymentSolver.read("{T}, Remove a charge counter from Vivid Grove: Add one mana of any color.", ALL)
            .sameAs(ManaPaymentSolver.read(rules.get(2), ALL)), "the picker's wording is the same ability");
    }

    /** Sowing Mycospawn, lost four times in one scripted game: the only green came from a {1} filter tapped last. */
    @Test
    void paysAnEldraziFromUrzaLandsTempleAndAFilter() {
        var filter = land("p1", "{1}, {T}: Add one mana of any color.");
        String two = "{T}: Add {C}{C}. Spend this mana only to cast colorless Eldrazi spells or activate abilities of colorless Eldrazi.";
        var temple = land("p2", "{T}: Add {C}.", two);
        var mine = land("p3", "{T}: Add {C}. If you control an Urza's Power-Plant and an Urza's Tower, add {C}{C} instead.");
        var labyrinth = land("p4", "{T}: Add {C}. If a card is exiled with {this}, add {C}{C} instead.");
        assertNotNull(ManaPaymentSolver.next("{G}{1}", List.of(filter, temple, mine), List.of(), ALL));
        assertNull(ManaPaymentSolver.next("{2}{G}{1}", List.of(filter, temple, mine, labyrinth), List.of(), ALL), "not a colorless Eldrazi");
        var paid = land("p2", "{T}: Add {C}.", ManaPaymentSolver.eldraziMana(two));
        assertNotNull(ManaPaymentSolver.next("{2}{G}{1}", List.of(filter, paid, mine, labyrinth), List.of(), ALL));
        assertNull(ManaPaymentSolver.next("{G}", List.of(filter, land("p2", ManaPaymentSolver.eldraziMana(two))), List.of(), ALL), "{C}{C} can't pay for the filter");
        assertEquals("p3", ManaPaymentSolver.next("{2}", List.of(land("p9", "{T}: Add {C}."), mine), List.of(), ALL).sourceId(), "may make more, so it goes first");
    }

    private static final String SIX = "{2}{G}{G}, {T}: Add {G}{G}{G}{G}{G}{G}. Spend this mana only to cast creature spells or activate abilities of creatures.";

    private static Source castle(boolean creature) {
        return land("castle", "{T}: Add {G}.", creature ? ManaPaymentSolver.creatureMana(SIX) : SIX);
    }

    /** Summoner's Pact, 2026-12-30_05-29-32: four lands pay {2}{G}{G}, once Sunken Citadel's chosen color is read. */
    @Test
    void sunkenCitadelsChosenColorPaysAPact() {
        var rules = List.of("{T}: Add one mana of the chosen color.",
            "{T}: Add two mana of the chosen color. Spend this mana only to activate abilities of land sources.", "Chosen color: <i>Green</i>");
        var citadel = land("citadel", rules.subList(0, 2).stream().map(r -> ManaPaymentSolver.whole(r, rules, "Sunken Citadel")).toArray(String[]::new));
        assertEquals("{T}: Add {G}.", citadel.abilities().get(0));
        assertNull(ManaPaymentSolver.read(citadel.abilities().get(1), ALL), "its second ability can't pay a Pact");
        String six = "{2}{G}{G}, {T}: Add {G}{G}{G}{G}{G}{G}. Spend this mana only to cast creature spells or activate abilities of creatures.";
        assertEquals(4, pay("{2}{G}{G}", List.of(land("a", "{T}: Add {G}.", six), land("b", "{T}: Add {G}.", six), land("f", "{T}: Add {G}."), citadel)).size());
        assertEquals(rules.get(0), ManaPaymentSolver.whole(rules.get(0), rules.subList(0, 2), "Sunken Citadel"), "no color shown: left unreadable");
    }

    /** Primeval Titan, 2026-12-30: Castle Garenbrig and four lands make six, but a land was tapped for Titan first. */
    @Test
    void castleGarenbrigIsFedByFourOtherLandsForACreature() {
        var growth = land("p2", "{T}: Add {G}{U}.");
        var lands = List.of(land("p1", "{T}: Add {G}."), growth, land("p3", "{T}: Add {C}."), castle(true));
        Step step = ManaPaymentSolver.next("{4}{G}{G}", lands, List.of(), ALL);
        assertEquals("castle", step.sourceId(), "the Castle is started before any other land is tapped");
        assertEquals(6, step.ability().made().size());
        assertEquals(Set.of("p1", "p2", "p3"), step.feeders().stream().map(Step::sourceId).collect(java.util.stream.Collectors.toSet()));
        // The bridge walks the feeders one prompt at a time, each for the Castle's own cost.
        String owed = "{2}{G}{G}";
        for (int left = 3; left > 0; left--) {
            assertEquals("castle", step.feeds());
            step = step.nextFeeder();
            assertEquals(left - 1, step.feeders().size());
            for (Color c : step.ability().made()) {
                owed = spend(owed, c);
            }
        }
        assertEquals("", owed);
        assertNull(step.feeder());
        assertNull(ManaPaymentSolver.next("{4}{G}{G}", List.of(lands.get(0), growth, lands.get(2), castle(false)), List.of(), ALL), "not a creature");
        assertNull(ManaPaymentSolver.next("{4}{G}{G}", List.of(lands.get(0), lands.get(2), castle(true)), List.of(), ALL), "two lands can't feed it");
    }

    @Test
    void castleGarenbrigIsOnlyALandWhenThatWillDo() {
        var lands = new ArrayList<Source>(List.of(castle(true)));
        for (int i = 0; i < 6; i++) {
            lands.add(land("f" + i, "{T}: Add {G}."));
        }
        for (String cost : List.of("{G}", "{1}{G}", "{3}{G}", "{4}{G}")) {
            assertTrue(ManaPaymentSolver.plan(cost, lands, List.of(), ALL).stream().allMatch(s -> s.feeders().isEmpty()), cost);
        }
        // Eight mana: the six it makes, with four lands behind it, and two more lands.
        assertEquals(3, ManaPaymentSolver.plan("{6}{G}{G}", lands, List.of(), ALL).size());
        // What Eldrazi Temple makes for the spell can't feed the Castle.
        var temple = land("t", ManaPaymentSolver.eldraziMana("{T}: Add {C}{C}. Spend this mana only to cast colorless Eldrazi spells or activate abilities of colorless Eldrazi."));
        assertNull(ManaPaymentSolver.next("{4}{G}{G}", List.of(castle(true), temple, land("a", "{T}: Add {G}."), land("b", "{T}: Add {G}.")), List.of(), ALL));
    }

    private static Set<Color> colorsFor(String cost, List<Source> sources, Set<Color> spent) {
        var colors = new java.util.HashSet<Color>(spent);
        for (Step step : ManaPaymentSolver.plan(cost, sources, List.of(), ALL, spent)) {
            colors.addAll(step.color() == null ? step.ability().made() : List.of(step.color()));
        }
        colors.remove(Color.C);
        return colors;
    }

    /** Engineered Explosives for one was paid with Urza's Saga's {C}, Mox Opal untapped: no counters (2026-12-30). */
    @Test
    void aSpellThatCountsColorsIsPaidWithAsManyAsPossible() {
        var saga = land("saga", "{T}: Add {C}.");
        var opal = land("opal", "{T}: Add one mana of any color.");
        assertEquals("opal", ManaPaymentSolver.plan("{1}", List.of(saga, opal), List.of(), ALL, Set.of()).get(0).sourceId());
        assertEquals("saga", ManaPaymentSolver.next("{1}", List.of(saga, opal), List.of(), ALL).sourceId(), "any other spell keeps the better land");
        // Prismatic Ending, X=3: the duals' first colors alone are W and U.
        var duals = List.of(land("a", "{T}: Add {W}.", "{T}: Add {U}."), land("b", "{T}: Add {W}.", "{T}: Add {B}."),
            land("c", "{T}: Add {W}.", "{T}: Add {G}."), land("d", "{T}: Add {W}."), land("e", "{T}: Add {W}."));
        assertEquals(Set.of(Color.W, Color.U, Color.B, Color.G), colorsFor("{3}{W}", duals, Set.of()));
        // Step by step, as the bridge pays: what is spent already isn't chosen again.
        assertEquals(Color.B, ManaPaymentSolver.plan("{1}", duals.subList(0, 2), List.of(), ALL, Set.of(Color.W, Color.U)).get(0).ability().made().get(0));
        assertTrue(ManaPaymentSolver.countsColors(List.of("<i>Converge</i> &mdash; Exile target nonland permanent")));
        assertTrue(ManaPaymentSolver.countsColors(List.of("Sunburst <i>(This enters with a charge counter on it for each color of mana spent to cast it.)</i>")));
        assertFalse(ManaPaymentSolver.countsColors(List.of("If {U} was spent to cast this spell, draw a card.")), "one wanted color is the pilot's choice");
    }

    @Test
    void countingColorsStaysQuickWithManyLands() {
        var lands = new ArrayList<Source>();
        for (int i = 0; i < 12; i++) {
            lands.add(vivid("v" + i, "WUBRG".substring(i % 5, i % 5 + 1)));
            lands.add(land("d" + i, "{T}: Add {W}.", "{T}: Add {" + "UBRG".charAt(i % 4) + "}."));
        }
        long start = System.nanoTime();
        assertEquals(5, colorsFor("{5}{W}", lands, Set.of()).size());
        assertTrue(System.nanoTime() - start < 2_000_000_000L);
    }

    @Test
    void findsTheSpellByItsNameInThePrompt() {
        assertTrue(ManaPaymentSolver.isFor("Pay {3}{G}Sowing Mycospawn [98f]", "Sowing Mycospawn"));
        assertFalse(ManaPaymentSolver.isFor("Pay {3}{G}Sowing Mycospawn [98f]", "Mycospawn"));
        assertFalse(ManaPaymentSolver.isFor("Select a target", ""));
    }

    @Test
    void usesFloatingManaFirst() {
        Step step = ManaPaymentSolver.next("{U}", List.of(land("p1", "{T}: Add {U}.")), List.of(Color.U), ALL);
        assertNull(step.sourceId());
        assertEquals(Color.U, step.color());
    }

    /** Mana Leak off an Island and a Spawn was offered, then cancelled one mana short (2026-12-31_21-09-15, decision 29). */
    @Test
    void anEldraziSpawnPaysWhenNothingElseCan() {
        Source island = land("p97", "{T}: Add {U}.");
        Source spawn = new Source("p134", List.of("Sacrifice this creature: Add {C}."), true);
        assertEquals(List.of("p97", "p134"), pay("{1}{U}", List.of(spawn, island)).stream().map(Step::sourceId).sorted(java.util.Comparator.reverseOrder()).toList());
        Source birds = new Source("p10", List.of("{T}: Add one mana of any color."), true);
        assertFalse(pay("{1}{U}", List.of(spawn, island, birds)).stream().anyMatch(s -> "p134".equals(s.sourceId())), "never while a tap will do");
        assertNull(ManaPaymentSolver.next("{U}{U}", List.of(spawn, island), List.of(), ALL), "its mana is colorless");
        assertEquals("Sacrifice {this}: Add {C}.", ManaPaymentSolver.whole("Sacrifice Eldrazi Scion Token: Add {C}.", List.of(), "Eldrazi Scion Token"));
    }

    @Test
    void neverPicksWhatToSacrifice() {
        assertNull(ManaPaymentSolver.next("{1}", List.of(land("p1", "Sacrifice a creature: Add {C}{C}.")), List.of(), ALL));
        assertNull(ManaPaymentSolver.next("{1}", List.of(land("p1", "Discard a card: Add {C}.")), List.of(), ALL));
    }

    @Test
    void staysOutOfWhatItCannotRead() {
        Source temple = land("p1", "{T}: Add {C}.", "{T}: Add {C}{C}. Spend this mana only to cast colorless Eldrazi spells or activate abilities of colorless Eldrazi.");
        assertEquals(List.of(ManaPaymentSolver.Color.C), ManaPaymentSolver.next("{1}", List.of(temple), List.of(), ALL).ability().made(), "its plain {C}, never the restricted {C}{C}");
        assertNull(ManaPaymentSolver.next("{2}", List.of(temple), List.of(), ALL));
        assertNull(ManaPaymentSolver.next("{1}", List.of(land("p3", "{T}: Add {G} for each Elf you control.")), List.of(), ALL));
        assertNull(ManaPaymentSolver.next("{B/P}", List.of(land("p2", "{T}: Add {B}.")), List.of(), ALL));
        assertTrue(ManaPaymentSolver.caresAboutColors(List.of("<i>Converge</i> &mdash; {this} deals X damage, where X is the number of colors of mana spent to cast this spell.")));
        assertFalse(ManaPaymentSolver.caresAboutColors(List.of("Draw two cards.")));
    }

    @Test
    void answersAColorQuestionOnlyWhenTheCostDecidesIt() {
        assertEquals(Color.B, ManaPaymentSolver.colorFor(null, "{2}{B}{B}", ALL));
        assertNull(ManaPaymentSolver.colorFor(null, "{B}{R}", ALL), "two colors help: leave it to the pilot");
        assertNotNull(ManaPaymentSolver.colorFor(null, "{2}", ALL));
        assertNull(ManaPaymentSolver.colorFor(null, "{B}", Set.of(Color.W, Color.U)));
    }

    @Test
    void readsTheCostFromXMagesPrompt() {
        assertEquals("{1}{G}", ManaPaymentSolver.owed("Pay {1}{G}<font color='#00FF00' object_id='x'>Treetop Village [57d]</font>"));
        assertNull(ManaPaymentSolver.owed("Select a target"));
        assertEquals(Set.of(Color.C, Color.W, Color.U), ManaPaymentSolver.landTypes(List.of("{T}: Add {C}.", "{W/U}, {T}: Add {W}{W}, {W}{U}, or {U}{U}.")));
    }

    @Test
    void aBigManaBaseIsSolvedQuickly() {
        var lands = new ArrayList<Source>();
        for (int i = 0; i < 6; i++) {
            lands.add(gate("g" + i));
            lands.add(vivid("v" + i, "WUBRG".substring(i % 5, i % 5 + 1)));
            lands.add(pool("r" + i));
        }
        long start = System.nanoTime();
        pay("{4}{U}{U}{B}{B}{B}{R}{R}", lands);
        assertTrue(System.nanoTime() - start < 5_000_000_000L);
    }
}
