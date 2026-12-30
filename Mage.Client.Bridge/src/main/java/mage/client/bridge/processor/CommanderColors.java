package mage.client.bridge.processor;

import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import mage.client.bridge.processor.ManaPaymentSolver.Color;
import mage.view.CardView;
import mage.view.CommandObjectView;
import mage.view.CommanderView;
import mage.view.GameView;
import mage.view.PlayerView;

/**
 * Magic Steve: what "any color in your commander's color identity" means for each player (Command Tower, Arcane Signet).
 *
 * XMage lists a commander only while it is in the command zone, so its colors are kept from the first time it is seen.
 * Unread, neither card could be in a planned payment: a payable Cultivate was tapped land by land and cancelled
 * (table bb07, 2026-12-30). A player whose commander was never seen has no colors here, and nothing changes for them.
 */
public final class CommanderColors {
    private static final Pattern IDENTITY = Pattern.compile("mana of any color in your commander's color identity", Pattern.CASE_INSENSITIVE);
    private static final Pattern SYMBOL = Pattern.compile("\\{([^}]+)\\}");
    private final Map<UUID, Set<Color>> seen = new ConcurrentHashMap<>();

    public void observe(GameView view) {
        if (view == null || view.getPlayers() == null) {
            return;
        }
        for (PlayerView player : view.getPlayers()) {
            if (player.getCommandObjectList() == null) {
                continue;
            }
            for (CommandObjectView object : player.getCommandObjectList()) {
                if (object instanceof CommanderView commander) {
                    Set<Color> colors = seen.computeIfAbsent(player.getPlayerId(), id -> EnumSet.noneOf(Color.class));
                    add(colors, commander);
                    if (commander.getSecondCardFace() != null) {
                        add(colors, commander.getSecondCardFace());
                    }
                }
            }
        }
    }

    private static void add(Set<Color> colors, CardView card) {
        colors.addAll(identity(card.getManaCostStr(), card.getRules()));
        if (card.getColor() != null) {
            if (card.getColor().isWhite()) colors.add(Color.W);
            if (card.getColor().isBlue()) colors.add(Color.U);
            if (card.getColor().isBlack()) colors.add(Color.B);
            if (card.getColor().isRed()) colors.add(Color.R);
            if (card.getColor().isGreen()) colors.add(Color.G);
        }
    }

    /** The colors of the mana symbols in a card's cost and rules. Reminder text, in parentheses, doesn't count. */
    static Set<Color> identity(String cost, Collection<String> rules) {
        var colors = EnumSet.noneOf(Color.class);
        String text = cost + " " + (rules == null ? "" : String.join(" ", rules)).replaceAll("\\([^)]*\\)", "");
        Matcher symbols = SYMBOL.matcher(text);
        while (symbols.find()) {
            for (String part : symbols.group(1).split("/")) {
                Color color = part.length() == 1 ? ManaPaymentSolver.color(part) : null;
                if (color != null && color != Color.C) {
                    colors.add(color);
                }
            }
        }
        return colors;
    }

    public Set<Color> of(UUID playerId) {
        return seen.getOrDefault(playerId, Set.of());
    }

    /** "one mana of any color in your commander's color identity" as "one mana of {U}{B}{G}"; other text as it is. */
    static String named(String text, Set<Color> colors) {
        return text == null || colors.isEmpty() ? text : IDENTITY.matcher(text).replaceFirst(Matcher.quoteReplacement("mana of " + symbols(colors)));
    }

    private static String symbols(Set<Color> colors) {
        return EnumSet.copyOf(colors).stream().map(c -> "{" + c + "}").collect(Collectors.joining());
    }

    /** The line shown under a permanent whose mana depends on it, or null. */
    public String line(UUID playerId, List<String> rules) {
        Set<Color> colors = of(playerId);
        return colors.isEmpty() || rules == null || rules.stream().noneMatch(rule -> IDENTITY.matcher(rule).find())
            ? null : "Your commander's colors: " + symbols(colors);
    }

    public void clear() {
        seen.clear();
    }
}
