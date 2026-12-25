package mage.client.bridge.processor;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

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
