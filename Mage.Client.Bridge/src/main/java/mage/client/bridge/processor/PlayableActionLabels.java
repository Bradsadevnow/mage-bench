package mage.client.bridge.processor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Preserve the engine's actual offered abilities, including those of cards in hand or graveyard. */
final class PlayableActionLabels {
    private PlayableActionLabels() {
    }

    static List<String> nonMana(List<String> abilities, List<String> manaAbilities) {
        var mana = new HashSet<>(manaAbilities);
        var result = new ArrayList<String>();
        for (String ability : abilities) {
            if (!mana.contains(ability)) {
                result.add(ability);
            }
        }
        return result;
    }

    /**
     * Magic Steve: XMage lists a split, adventure or double-faced card once for the whole card and again for each part, and
     * the view knows only the whole card. A part whose every ability a card in view already offers is that card again
     * ("Not on the board shown: Cast Boom" beside Boom // Bust, 2026-12-30). Each offer in view accounts for one part, so
     * a card that really isn't in view keeps its choice.
     */
    static <K> Set<K> repeatedParts(Map<K, List<String>> notInView, Collection<List<String>> inView) {
        var offers = new HashMap<String, Integer>();
        for (List<String> abilities : inView) {
            for (String ability : abilities) {
                offers.merge(ability, 1, Integer::sum);
            }
        }
        var repeated = new HashSet<K>();
        for (Map.Entry<K, List<String>> part : notInView.entrySet()) {
            var left = new HashMap<>(offers);
            boolean all = !part.getValue().isEmpty();
            for (String ability : part.getValue()) {
                all &= left.merge(ability, -1, Integer::sum) >= 0;
            }
            if (all) {
                offers = left;
                repeated.add(part.getKey());
            }
        }
        return repeated;
    }

    static String action(List<String> abilities, boolean land, boolean onBattlefield) {
        if (!abilities.isEmpty()) {
            if (abilities.stream().allMatch(s -> s.startsWith("Cast "))) {
                return "cast";
            }
            if (abilities.stream().allMatch(s -> s.startsWith("Play "))) {
                return "land";
            }
            return "activate";
        }
        return onBattlefield ? "activate" : land ? "land" : "cast";
    }
}
