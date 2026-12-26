package mage.client.bridge.processor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Pays part of a spell by tapping artifacts (improvise), planned with the mana before anything is tapped.
 *
 * XMage offers improvise as a "special" answer to "Pay {5}{U}", and only after all mana abilities are done. The bridge
 * never sent it: Kappa Cannoneer was cancelled 4 times out of 4 with untapped artifacts in play (2026-12-26).
 *
 * Artifacts that don't make mana go first, creatures only when the cost needs them, and mana covers what is left. A
 * Treasure is tapped for {1} rather than sacrificed, unless its color is needed.
 */
final class ImprovisePayment {
    /** An untapped artifact he controls. `taps`: it has its own use for {T}. */
    record Artifact(String id, boolean creature, boolean taps) {
    }

    /** The next move: a mana step, or (step null) the artifacts to tap now for all that is still owed. */
    record Plan(ManaPaymentSolver.Step step, List<String> artifacts) {
    }

    private static final Pattern IMPROVISE = Pattern.compile("^\\s*improvise\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern GENERIC = Pattern.compile("\\{(\\d+)\\}");

    private ImprovisePayment() {
    }

    static boolean has(Collection<String> rules) {
        return rules != null && rules.stream().filter(r -> r != null)
            .anyMatch(r -> IMPROVISE.matcher(r.replaceAll("<[^>]+>", "")).find());
    }

    /** Null: mana and artifacts together don't cover it, or it can't be read. */
    static Plan next(String owed, List<ManaPaymentSolver.Source> sources, List<Artifact> artifacts,
                     List<ManaPaymentSolver.Color> pool, Set<ManaPaymentSolver.Color> landTypes) {
        if (owed == null || artifacts.isEmpty()) {
            return null;
        }
        var spare = new ArrayList<Artifact>();       // makes no mana that can be planned
        var sacrificed = new ArrayList<Artifact>();  // makes mana only by being sacrificed
        for (Artifact artifact : artifacts) {
            List<ManaPaymentSolver.Ability> mana = sources.stream().filter(s -> s.id().equals(artifact.id()))
                .flatMap(s -> s.abilities().stream()).map(text -> ManaPaymentSolver.read(text, landTypes)).filter(a -> a != null).toList();
            if (mana.isEmpty()) {
                spare.add(artifact);
            } else if (mana.stream().allMatch(a -> a.text().toLowerCase(java.util.Locale.ROOT).contains("sacrifice"))) {
                sacrificed.add(artifact);
            }
        }
        spare.sort(Comparator.comparing(Artifact::creature).thenComparing(Artifact::taps));
        List<Artifact> still = spare.stream().filter(a -> !a.creature()).toList();
        for (List<Artifact> tapped : List.of(
                Stream.concat(still.stream(), sacrificed.stream()).toList(), still,
                Stream.concat(Stream.concat(still.stream(), sacrificed.stream()), spare.stream().filter(Artifact::creature)).toList(), spare)) {
            Plan plan = with(tapped.stream().map(Artifact::id).toList(), owed, sources, pool, landTypes);
            if (plan != null) {
                return plan;
            }
        }
        return null;
    }

    private static Plan with(List<String> artifacts, String owed, List<ManaPaymentSolver.Source> sources,
                             List<ManaPaymentSolver.Color> pool, Set<ManaPaymentSolver.Color> landTypes) {
        int generic = 0;
        Matcher m = GENERIC.matcher(owed);
        while (m.find()) {
            generic += Integer.parseInt(m.group(1));
        }
        int paid = Math.min(generic, artifacts.size());
        if (paid == 0) {
            return null;
        }
        String rest = GENERIC.matcher(owed).replaceAll("") + (generic > paid ? "{" + (generic - paid) + "}" : "");
        if (rest.isEmpty()) {
            return new Plan(null, artifacts.subList(0, paid));
        }
        ManaPaymentSolver.Step step = ManaPaymentSolver.next(rest,
            sources.stream().filter(s -> !artifacts.contains(s.id())).toList(), pool, landTypes);
        return step == null ? null : new Plan(step, List.of());
    }
}
