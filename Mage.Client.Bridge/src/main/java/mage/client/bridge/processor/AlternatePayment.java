package mage.client.bridge.processor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Pays part of a spell with something other than mana: artifacts (improvise), creatures (convoke) or graveyard cards
 * (delve), planned with the mana before anything is tapped or exiled.
 *
 * XMage offers each as a "special" answer to "Pay {5}{U}", and only after all mana abilities are done. The bridge
 * never sent it: Kappa Cannoneer was cancelled 4 times out of 4 with untapped artifacts in play (2026-12-26).
 *
 * Artifacts and graveyard cards are cheap to give, so they pay first and lands stay untapped. A tapped creature can't
 * block, so for convoke mana pays first and as few creatures as possible make up the rest.
 */
final class AlternatePayment {
    enum Kind {
        IMPROVISE("improvise", "improvise"), CONVOKE("convoke", "convoke"), DELVE("delve", "from your graveyard");

        /** `keyword` starts the spell's rule and names the special action; `prompt` is in XMage's question about what to use. */
        final String keyword;
        final String prompt;

        Kind(String keyword, String prompt) {
            this.keyword = keyword;
            this.prompt = prompt;
        }
    }

    /**
     * One thing that can pay {1}. `reluctant`: only when the cost needs it. `order`: lowest given first.
     * `colors`: for convoke, the mana it can pay instead of {1}.
     */
    record Helper(String id, boolean reluctant, int order, Set<ManaPaymentSolver.Color> colors) {
        Helper(String id, boolean reluctant, int order) {
            this(id, reluctant, order, Set.of());
        }
    }

    /** The next move: a mana step, or (step null) what to give now. `color` answers convoke's color question. */
    record Plan(ManaPaymentSolver.Step step, List<String> give, ManaPaymentSolver.Color color) {
    }

    private static final Pattern GENERIC = Pattern.compile("\\{(\\d+)\\}");
    private static final Pattern FROM_GRAVEYARD = Pattern.compile(
        "^\\s*(?:flashback|escape|disturb|jump-start|retrace|aftermath|unearth|embalm|eternalize|encore|dredge|scavenge|recover|harmonize|mayhem)\\b"
            + "|(?:\\{this\\}|this card) from your graveyard", Pattern.CASE_INSENSITIVE);
    private static final String CONVOKED = "convoke:";

    private AlternatePayment() {
    }

    /** The one this spell has, or null. */
    static Kind of(Collection<String> rules) {
        for (Kind kind : Kind.values()) {
            if (rules != null && rules.stream().filter(r -> r != null)
                    .anyMatch(r -> r.replaceAll("<[^>]+>", "").trim().toLowerCase(Locale.ROOT).matches("(?s)" + kind.keyword + "\\b.*"))) {
                return kind;
            }
        }
        return null;
    }

    /** A card he could still use from the graveyard. */
    static boolean usableFromGraveyard(Collection<String> rules) {
        return rules != null && rules.stream().filter(r -> r != null).anyMatch(r -> FROM_GRAVEYARD.matcher(r.replaceAll("<[^>]+>", "")).find());
    }

    /** Null: all of it together doesn't cover the cost, or it can't be read. */
    static Plan next(Kind kind, String owed, List<ManaPaymentSolver.Source> sources, List<Helper> helpers,
                     List<ManaPaymentSolver.Color> pool, Set<ManaPaymentSolver.Color> landTypes) {
        if (owed == null || helpers.isEmpty()) {
            return null;
        }
        List<Helper> sorted = helpers.stream().sorted(Comparator.comparing(Helper::reluctant).thenComparingInt(Helper::order)).toList();
        return kind == Kind.CONVOKE ? convoke(owed, sources, sorted, pool, landTypes) : generic(owed, sources, sorted, pool, landTypes);
    }

    private static List<ManaPaymentSolver.Ability> mana(Helper helper, List<ManaPaymentSolver.Source> sources, Set<ManaPaymentSolver.Color> landTypes) {
        return sources.stream().filter(s -> s.id().equals(helper.id())).flatMap(s -> s.abilities().stream())
            .map(text -> ManaPaymentSolver.read(text, landTypes)).filter(a -> a != null).toList();
    }

    private static Plan generic(String owed, List<ManaPaymentSolver.Source> sources, List<Helper> helpers,
                                List<ManaPaymentSolver.Color> pool, Set<ManaPaymentSolver.Color> landTypes) {
        var spare = new ArrayList<Helper>();       // makes no mana that can be planned
        var sacrificed = new ArrayList<Helper>();  // makes mana only by being sacrificed
        for (Helper helper : helpers) {
            List<ManaPaymentSolver.Ability> mana = mana(helper, sources, landTypes);
            if (mana.isEmpty()) {
                spare.add(helper);
            } else if (mana.stream().allMatch(a -> a.text().toLowerCase(Locale.ROOT).contains("sacrifice"))) {
                sacrificed.add(helper);
            }
        }
        List<Helper> free = spare.stream().filter(h -> !h.reluctant()).toList();
        for (List<Helper> given : List.of(
                Stream.concat(free.stream(), sacrificed.stream()).toList(), free,
                Stream.concat(Stream.concat(free.stream(), sacrificed.stream()), spare.stream().filter(Helper::reluctant)).toList(), spare)) {
            Plan plan = with(given.stream().map(Helper::id).toList(), owed, sources, pool, landTypes);
            if (plan != null) {
                return plan;
            }
        }
        return null;
    }

    private static Plan with(List<String> given, String owed, List<ManaPaymentSolver.Source> sources,
                             List<ManaPaymentSolver.Color> pool, Set<ManaPaymentSolver.Color> landTypes) {
        int generic = 0;
        Matcher m = GENERIC.matcher(owed);
        while (m.find()) {
            generic += Integer.parseInt(m.group(1));
        }
        int paid = Math.min(generic, given.size());
        if (paid == 0) {
            return null;
        }
        String rest = GENERIC.matcher(owed).replaceAll("") + (generic > paid ? "{" + (generic - paid) + "}" : "");
        if (rest.isEmpty()) {
            return new Plan(null, given.subList(0, paid), null);
        }
        ManaPaymentSolver.Step step = ManaPaymentSolver.next(rest,
            sources.stream().filter(s -> !given.contains(s.id())).toList(), pool, landTypes);
        return step == null ? null : new Plan(step, List.of(), null);
    }

    /** Creatures join the mana search at a creature's price, so lands go first and few are tapped. One at a time: XMage asks again. */
    private static Plan convoke(String owed, List<ManaPaymentSolver.Source> sources, List<Helper> helpers,
                                List<ManaPaymentSolver.Color> pool, Set<ManaPaymentSolver.Color> landTypes) {
        if (owed.contains("{C}")) {
            return null;   // a creature pays generic or its color, never a colorless symbol
        }
        var all = new ArrayList<>(sources);
        for (Helper helper : helpers) {
            if (!mana(helper, sources, landTypes).isEmpty()) {
                continue;   // it makes mana: the search can already tap it for that
            }
            all.removeIf(s -> s.id().equals(helper.id()));
            all.add(new ManaPaymentSolver.Source(CONVOKED + helper.id(), Stream.concat(Stream.of("{T}: Add {C}."),
                helper.colors().stream().sorted().map(color -> "{T}: Add {" + color + "}.")).toList(), true));
        }
        List<ManaPaymentSolver.Step> steps = ManaPaymentSolver.plan(owed, all, pool, landTypes);
        if (steps == null) {
            return null;
        }
        // No mana ability can be used once a creature has been tapped for convoke.
        for (ManaPaymentSolver.Step step : steps) {
            if (step.sourceId() == null || !step.sourceId().startsWith(CONVOKED)) {
                return new Plan(step, List.of(), null);
            }
        }
        ManaPaymentSolver.Step tap = steps.get(0);
        return new Plan(null, List.of(tap.sourceId().substring(CONVOKED.length())), tap.ability().made().get(0));
    }
}
