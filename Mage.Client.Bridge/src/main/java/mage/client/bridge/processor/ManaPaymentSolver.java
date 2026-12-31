package mage.client.bridge.processor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Works out a whole payment before the first land is tapped.
 *
 * XMage names the cost still owed at every step ("Pay {B}{R}Jund Charm"). Tapping the first land in play and asking the
 * pilot which mana to make lost 72 payments in 82 games (2026-12-24): a Vivid land made white with {B} owed, and a
 * filter land was started with nothing to pay its own {W/U}. This picks sources that pay all of it, or answers null.
 *
 * An ability it can't read (a spending restriction, an amount that varies, an activation condition) is left out of the
 * plan. When the rest can't pay it returns null, and the caller keeps its earlier behaviour.
 */
public final class ManaPaymentSolver {
    public enum Color { W, U, B, R, G, C }

    /** One permanent that can make mana now, with XMage's text for each of its usable mana abilities. */
    record Source(String id, List<String> abilities, boolean creature) {
    }

    /**
     * What one ability makes. `any` is the set to choose one color from (`count` copies); `made` is fixed mana.
     * `feed` is the mana the ability itself costs, without its outer braces (a filter land's "W/U", Castle Garenbrig's
     * "2}{G}{G"), or null.
     */
    record Ability(String text, String feed, List<Color> made, Set<Color> any, int count, int price) {
        /** The same ability however XMage words it in the picker. */
        boolean sameAs(Ability other) {
            return other != null && Objects.equals(feed, other.feed) && made.equals(other.made)
                && any.equals(other.any) && count == other.count && price == other.price;
        }
    }

    /**
     * Tap `sourceId` (null: use floating mana) for `ability`, choosing `color` if asked. `feeders` are the taps still to
     * make for the own cost of `feeds`: this source, or the one this step is itself a feeder of.
     */
    record Step(String sourceId, Ability ability, Color color, List<Step> feeders, String feeds) {
        Step feeder() {
            return feeders.isEmpty() ? null : feeders.get(0);
        }

        /** The next tap for the source being fed, carrying the ones after it. */
        Step nextFeeder() {
            Step first = feeders.get(0);
            return new Step(first.sourceId, first.ability, first.color, feeders.subList(1, feeders.size()), feeds);
        }
    }

    private static final int MAX_NODES = 60_000;
    /** Counting colors tries a new color first and sorts at every step, so it finds a good payment early and stops sooner. */
    private static final int MAX_COUNTED_NODES = 4_000;
    private static final Pattern COST = Pattern.compile("^\\s*(?:Pay\\s+)?((?:\\{[^}]+\\})+)");
    private static final Pattern SYMBOL = Pattern.compile("\\{([^}]+)\\}");
    private static final Pattern ABILITY = Pattern.compile("^([^:]+):\\s*Add\\s+(.+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DAMAGE = Pattern.compile("\\.\\s+[^.]+ deals? (\\d+) damage to you\\.?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern LAST_COUNTER = Pattern.compile("\\.\\s+If there are no \\S+ counters on [^.]+, sacrifice [^.]+\\.?$", Pattern.CASE_INSENSITIVE);
    /** Urza's Tower: at least the first amount is certain, and any more is seen floating at the next step. */
    private static final Pattern INSTEAD = Pattern.compile("\\.\\s+If [^.]+, add (?:\\{[WUBRGC]\\})+ instead\\.?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern ELDRAZI_ONLY = Pattern.compile("\\.\\s+Spend this mana only to cast colorless Eldrazi spells.*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern LIFE = Pattern.compile("^Pay (\\d+) life$", Pattern.CASE_INSENSITIVE);
    private static final Pattern COUNTER = Pattern.compile("^Remove (?:a|an|one) \\S+ counter from .+$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SACRIFICE = Pattern.compile("^Sacrifice .+$", Pattern.CASE_INSENSITIVE);
    /** Eldrazi Spawn's whole cost. "Sacrifice a creature" (Phyrexian Altar) is the pilot's choice, never this. */
    private static final Pattern SACRIFICE_SELF = Pattern.compile("^Sacrifice (?:\\{this\\}|this (?:artifact|creature|permanent|token|land|enchantment))$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CREATURE_ONLY = Pattern.compile("\\.\\s+Spend this mana only to cast creature spells(?: or activate abilities of creatures)?\\.?$", Pattern.CASE_INSENSITIVE);
    /** Left on a restricted ability that may pay for this spell: it still can't pay for another land's ability. */
    private static final String THIS_SPELL_ONLY = ". (this spell only)";
    /** Castle Garenbrig's {2}{G}{G}. */
    private static final Pattern BIG_FEED = Pattern.compile("^(?:\\{(?:\\d|[WUBRGC])\\}){2,}$");
    private static final Pattern COUNTS_COLORS = Pattern.compile("\\b(?:converge|sunburst)\\b|colors? of mana spent", Pattern.CASE_INSENSITIVE);
    private static final Pattern FEED = Pattern.compile("^\\{(?:[1WUBRGC]|[WUBRG]/[WUBRG])\\}$");
    private static final Pattern FIXED = Pattern.compile("^(?:\\{[WUBRGC]\\})+$");
    private static final Pattern ANY = Pattern.compile("^(one|two|three) mana of any (?:one )?color$", Pattern.CASE_INSENSITIVE);
    /** Command Tower with the commander's colors filled in (CommanderColors). */
    private static final Pattern ONE_OF = Pattern.compile("^one mana of ((?:\\{[WUBRG]\\})+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CHOSEN_COLOR_MANA = Pattern.compile("\\bAdd (one|two|three) mana of the chosen color", Pattern.CASE_INSENSITIVE);
    private static final Pattern CHOSEN_COLOR = Pattern.compile("^Chosen color:\\s*(\\w+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern LANDS = Pattern.compile("^one mana of any type that a land you control could produce$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CARES_ABOUT_COLORS = Pattern.compile(
        "\\b(?:converge|sunburst|adamant)\\b|mana (?:was |were )?spent to cast|colors? of mana spent|\\} was spent", Pattern.CASE_INSENSITIVE);

    private ManaPaymentSolver() {
    }

    /** The mana symbols at the start of "Pay {1}{G}Treetop Village", or null. */
    static String owed(String message) {
        Matcher m = COST.matcher(message == null ? "" : message);
        return m.find() ? m.group(1) : null;
    }

    /** Does "Pay {3}{G}Sowing Mycospawn [98f]" name this card? */
    static boolean isFor(String message, String name) {
        Matcher m = COST.matcher(message == null ? "" : message);
        return m.find() && name != null && !name.isEmpty()
            && message.substring(m.end()).replaceFirst("\\s*\\[[0-9a-f]+\\]\\s*$", "").trim().equals(name);
    }

    /** A spell that looks at which mana paid for it: the cheapest payment isn't the right one. */
    static boolean caresAboutColors(Collection<String> rules) {
        return rules != null && rules.stream().filter(Objects::nonNull).anyMatch(r -> CARES_ABOUT_COLORS.matcher(r).find());
    }

    /** A spell that counts the colors that paid for it (converge, sunburst): the more different ones the better. */
    static boolean countsColors(Collection<String> rules) {
        return rules != null && rules.stream().filter(Objects::nonNull).anyMatch(r -> COUNTS_COLORS.matcher(r).find());
    }

    /** Every type the lands with these rules could make, whatever their abilities cost (Reflecting Pool). */
    static Set<Color> landTypes(Collection<String> rules) {
        var types = EnumSet.noneOf(Color.class);
        for (String rule : rules) {
            int at = rule == null ? -1 : rule.indexOf("Add ");
            if (at < 0) {
                continue;
            }
            String effect = rule.substring(at);
            Matcher m = SYMBOL.matcher(effect);
            while (m.find()) {
                Color color = color(m.group(1));
                if (color != null) {
                    types.add(color);
                }
            }
            if (effect.contains("of any color") || effect.contains("of any one color")) {
                types.addAll(EnumSet.range(Color.W, Color.G));
            }
        }
        return types;
    }

    /**
     * XMage cuts a long ability name at about fifty characters ("{T}, Remove a charge counter from {this}: Add one...").
     * The whole line is in the permanent's own rules; the text is returned as given when no single rule matches.
     */
    static String whole(String text, Collection<String> rules, String name) {
        if (text == null || rules == null) {
            return text;
        }
        if (name != null && !name.isEmpty()) {
            text = text.replace("Sacrifice " + name + ":", "Sacrifice {this}:");
        }
        if (!text.endsWith("...")) {
            return withChosenColor(text, rules);
        }
        String head = generic(text.substring(0, text.length() - 3), name);
        List<String> found = rules.stream().filter(Objects::nonNull).map(r -> generic(r, name)).filter(r -> r.startsWith(head)).distinct().toList();
        return withChosenColor(found.size() == 1 ? found.get(0) : text, rules);
    }

    /**
     * Sunken Citadel's "Add one mana of the chosen color", with the color its own rules show ("Chosen color: Green"). Unread, a
     * Pact four lands could pay had no plan, and the pilot was asked and lost (2026-12-30_05-29-32).
     */
    private static String withChosenColor(String text, Collection<String> rules) {
        Matcher chosen = CHOSEN_COLOR_MANA.matcher(text);
        if (!chosen.find()) {
            return text;
        }
        Color color = rules.stream().filter(Objects::nonNull).map(r -> CHOSEN_COLOR.matcher(generic(r, null))).filter(Matcher::find)
            .map(m -> color(m.group(1))).filter(Objects::nonNull).findFirst().orElse(null);
        int count = switch (chosen.group(1).toLowerCase(java.util.Locale.ROOT)) {
            case "one" -> 1;
            case "two" -> 2;
            default -> 3;
        };
        return color == null ? text : text.substring(0, chosen.start(1)) + ("{" + color + "}").repeat(count) + text.substring(chosen.end());
    }

    private static String generic(String text, String name) {
        String plain = text.replaceAll("<[^>]+>", "").replace("&mdash;", "—").trim();
        return name == null || name.isEmpty() ? plain : plain.replace(name, "{this}");
    }

    /** Eldrazi Temple's {C}{C}, as plain mana when what is being paid for is a colorless Eldrazi. */
    static String eldraziMana(String text) {
        return ELDRAZI_ONLY.matcher(text).replaceFirst(THIS_SPELL_ONLY);
    }

    /** Castle Garenbrig's six {G}, as plain mana when what is being paid for is a creature. */
    static String creatureMana(String text) {
        return CREATURE_ONLY.matcher(text).replaceFirst(THIS_SPELL_ONLY);
    }

    /** One mana ability, or null when it says something this can't carry. */
    static Ability read(String text, Set<Color> landTypes) {
        String line = text == null ? "" : text.replaceAll("<[^>]+>", "").replaceAll("^\\s*\\d+\\.\\s+", "").trim();
        Matcher m = ABILITY.matcher(line);
        if (!m.matches()) {
            return null;
        }
        String feed = null;
        int price = 0;
        boolean spends = false;   // it taps, or it is gone: either way it can be used once
        for (String part : m.group(1).split(",\\s*")) {
            String cost = part.trim();
            Matcher life = LIFE.matcher(cost);
            if (cost.equals("{T}")) {
                spends = true;
            } else if (feed == null && (FEED.matcher(cost).matches() || BIG_FEED.matcher(cost).matches())) {
                feed = cost.substring(1, cost.length() - 1);
            } else if (life.matches()) {
                price += 3 * Integer.parseInt(life.group(1));
            } else if (COUNTER.matcher(cost).matches()) {
                price += 4;
            } else if (SACRIFICE.matcher(cost).matches()) {
                price += 20;
                spends |= SACRIFICE_SELF.matcher(cost).matches();
            } else {
                return null;
            }
        }
        if (!spends) {
            return null;
        }
        String effect = LAST_COUNTER.matcher(m.group(2).trim().replace(THIS_SPELL_ONLY, "")).replaceFirst("");
        effect = INSTEAD.matcher(effect).replaceFirst("");
        Matcher damage = DAMAGE.matcher(effect);
        if (damage.find()) {
            price += 3 * Integer.parseInt(damage.group(1));
            effect = effect.substring(0, damage.start());
        }
        effect = effect.replaceAll("\\.$", "").trim();
        if (FIXED.matcher(effect).matches()) {
            var made = new ArrayList<Color>();
            Matcher s = SYMBOL.matcher(effect);
            while (s.find()) {
                made.add(color(s.group(1)));
            }
            return new Ability(line, feed, List.copyOf(made), Set.of(), 0, price);
        }
        Matcher any = ANY.matcher(effect);
        if (any.matches()) {
            int count = switch (any.group(1).toLowerCase(java.util.Locale.ROOT)) {
                case "one" -> 1;
                case "two" -> 2;
                default -> 3;
            };
            return new Ability(line, feed, List.of(), EnumSet.range(Color.W, Color.G), count, price);
        }
        Matcher oneOf = ONE_OF.matcher(effect);
        if (oneOf.matches()) {
            var colors = EnumSet.noneOf(Color.class);
            Matcher s = SYMBOL.matcher(oneOf.group(1));
            while (s.find()) {
                colors.add(color(s.group(1)));
            }
            return new Ability(line, feed, List.of(), colors, 1, price);
        }
        if (LANDS.matcher(effect).matches() && !landTypes.isEmpty()) {
            return new Ability(line, feed, List.of(), EnumSet.copyOf(landTypes), 1, price);
        }
        return null;
    }

    /** The first tap of a payment that covers `cost`, or null: it can't be paid from what is readable here. */
    static Step next(String cost, List<Source> sources, List<Color> pool, Set<Color> landTypes) {
        List<Step> steps = plan(cost, sources, pool, landTypes);
        return steps == null ? null : steps.get(0);
    }

    /** Every tap of that payment, in the order to make them, or null. */
    static List<Step> plan(String cost, List<Source> sources, List<Color> pool, Set<Color> landTypes) {
        return plan(cost, sources, pool, landTypes, null);
    }

    /** `spent`: the colors that already paid for a spell that counts them, so each tap adds a new one if it can; else null. */
    static List<Step> plan(String cost, List<Source> sources, List<Color> pool, Set<Color> landTypes, Set<Color> spent) {
        Owed owed = Owed.parse(cost);
        if (owed == null) {
            return null;
        }
        var options = new ArrayList<Option>();
        for (Color mana : new HashSet<>(pool)) {
            for (int i = 0; i < pool.stream().filter(mana::equals).count(); i++) {
                options.add(new Option("pool:" + mana + i, "pool:" + mana, null, mana, List.of(mana), 0));
            }
        }
        for (Source source : sources) {
            var read = new ArrayList<Ability>();
            for (String text : source.abilities()) {
                Ability ability = read(text, landTypes);
                if (ability != null) {
                    read.add(ability);
                }
            }
            String like = read.stream().map(a -> a.feed() + a.made() + a.any() + a.count() + "/" + a.price()).sorted().toList()
                + (source.creature() ? "creature" : "");
            var colors = EnumSet.noneOf(Color.class);
            read.forEach(a -> { colors.addAll(a.made()); colors.addAll(a.any()); });
            for (Ability ability : read) {
                // Tenths prefer the least flexible land among equals; a whole point is one more permanent tapped.
                int price = 10 + 10 * ability.price() + (source.creature() ? 60 : 0) + colors.size()
                    - (ability.text().endsWith("instead.") ? 5 : 0);   // tapped early: it may make more
                if (ability.any().isEmpty()) {
                    options.add(new Option(source.id(), like, ability, null, ability.made(), price));
                } else {
                    for (Color color : ability.any()) {
                        options.add(new Option(source.id(), like, ability, color, java.util.Collections.nCopies(ability.count(), color), price));
                    }
                }
            }
        }
        options.sort(Comparator.comparingInt(Option::price));
        var search = new Search(options);
        var counted = spent == null ? null : EnumSet.noneOf(Color.class);
        if (counted != null) {
            counted.addAll(spent);
        }
        search.visit(owed, new HashSet<>(), new ArrayList<>(), 0, counted, null);
        if (search.best == null || search.best.isEmpty()) {
            return null;
        }
        // Spend floating mana first, then the least flexible sources, so each later choice has the fewest ways to go wrong.
        return search.best.stream()
            .sorted(Comparator.comparingInt((Use use) -> use.option().ability() == null ? 0 : 1)
                .thenComparingInt(use -> use.option().price()))
            .map(Use::step).toList();
    }

    /**
     * The color to name when XMage asks mid-payment: the planned one if it is offered, else the only one that helps.
     * Null leaves the question to the pilot.
     */
    static Color colorFor(Step step, String cost, Collection<Color> offered) {
        if (step != null && step.color() != null && offered.contains(step.color())) {
            return step.color();
        }
        Owed owed = Owed.parse(cost);
        if (owed == null || offered.isEmpty()) {
            return null;
        }
        List<Color> useful = offered.stream().filter(owed::wantsColor).distinct().toList();
        if (useful.size() == 1) {
            return useful.get(0);
        }
        return useful.isEmpty() && owed.generic() > 0 ? offered.iterator().next() : null;
    }

    public static Color color(String name) {
        return switch (name == null ? "" : name.toUpperCase(java.util.Locale.ROOT)) {
            case "W", "WHITE" -> Color.W;
            case "U", "BLUE" -> Color.U;
            case "B", "BLACK" -> Color.B;
            case "R", "RED" -> Color.R;
            case "G", "GREEN" -> Color.G;
            case "C", "COLORLESS" -> Color.C;
            default -> null;
        };
    }

    private record Option(String id, String like, Ability ability, Color color, List<Color> mana, int price) {
    }

    private record Use(Option option, List<Option> feeders) {
        Step step() {
            String id = option.ability() == null ? null : option.id();
            return new Step(id, option.ability(), option.color(), feeders.stream()
                .map(f -> new Step(f.ability() == null ? null : f.id(), f.ability(), f.color(), List.of(), id)).toList(), id);
        }
    }

    /** A land with a big cost of its own, being fed: what it leaves owed, and where its feeders start in `uses`. */
    private record Feeding(Option option, Owed then, int from) {
    }

    /** A cost still to pay. Mana goes to its own colored symbol first, then a hybrid, then generic, as XMage assigns it. */
    private record Owed(List<Color> pips, List<Set<Color>> hybrids, int generic) {
        static Owed parse(String cost) {
            var pips = new ArrayList<Color>();
            var hybrids = new ArrayList<Set<Color>>();
            int generic = 0;
            Matcher m = SYMBOL.matcher(cost == null ? "" : cost);
            boolean found = false;
            while (m.find()) {
                found = true;
                String symbol = m.group(1);
                if (symbol.matches("\\d{1,2}")) {
                    generic += Integer.parseInt(symbol);
                } else if (color(symbol) != null && symbol.length() == 1) {
                    pips.add(color(symbol));
                } else if (symbol.matches("[WUBRG]/[WUBRG]")) {
                    hybrids.add(EnumSet.of(color(symbol.substring(0, 1)), color(symbol.substring(2))));
                } else {
                    return null;
                }
            }
            return found ? new Owed(pips, hybrids, generic) : null;
        }

        boolean paid() {
            return pips.isEmpty() && hybrids.isEmpty() && generic == 0;
        }

        boolean wantsColor(Color mana) {
            return pips.contains(mana) || hybrids.stream().anyMatch(h -> h.contains(mana));
        }

        /** Does this mana help with the next part to pay? Colored symbols come before generic. */
        boolean paysNext(List<Color> mana) {
            if (!pips.isEmpty()) {
                return mana.contains(pips.get(0));
            }
            return hybrids.isEmpty() ? !mana.isEmpty() : mana.stream().anyMatch(hybrids.get(0)::contains);
        }

        Owed after(List<Color> mana) {
            var p = new ArrayList<>(pips);
            var h = new ArrayList<>(hybrids);
            int g = generic;
            for (Color color : mana) {
                if (p.remove(color)) {
                    continue;
                }
                var hybrid = h.stream().filter(x -> x.contains(color)).findFirst();
                if (hybrid.isPresent()) {
                    h.remove(hybrid.get());
                } else if (g > 0) {
                    g--;
                }
            }
            return new Owed(p, h, g);
        }
    }

    private static final class Search {
        private final List<Option> options;
        private List<Use> best;
        private int bestPrice = Integer.MAX_VALUE;
        private int nodes;

        Search(List<Option> options) {
            this.options = options;
        }

        /** `counted`: the colors spent so far on a spell that counts them, or null. */
        void visit(Owed owed, Set<String> used, List<Use> uses, int price, Set<Color> counted, Feeding feeding) {
            if (price >= bestPrice || ++nodes > (counted == null ? MAX_NODES : MAX_COUNTED_NODES)) {
                return;
            }
            if (owed.paid() && feeding != null) {
                var fed = new ArrayList<>(uses.subList(0, feeding.from()));
                fed.add(new Use(feeding.option(), uses.subList(feeding.from(), uses.size()).stream().map(Use::option).toList()));
                visit(feeding.then(), used, fed, price, counted, null);
                return;
            }
            if (owed.paid()) {
                best = List.copyOf(uses);
                bestPrice = price;
                return;
            }
            var tried = new HashSet<String>();   // two Islands are one try
            List<Option> order = options;
            if (counted != null) {
                order = new ArrayList<>(options);   // a new color first, so the first payment found is already a good one
                order.sort(Comparator.comparingInt(option -> repeats(option, counted)));
            }
            for (Option option : order) {
                if (used.contains(option.id()) || !owed.paysNext(option.mana())
                        || !tried.add(option.like() + "|" + option.color() + option.mana() + feedOf(option))) {
                    continue;
                }
                if (feeding != null && (feedOf(option) != null || spellOnly(option))) {
                    continue;
                }
                if (feedOf(option) == null) {
                    take(owed, used, uses, price, new Use(option, List.of()), counted, feeding);
                    continue;
                }
                if (feedOf(option).contains("}")) {
                    // Pay the land's own cost next, then go on with what its mana leaves. The 5 is for mana it may waste.
                    used.add(option.id());
                    visit(Owed.parse("{" + feedOf(option) + "}"), used, uses,
                        price + option.price() + 5 + REPEAT * repeats(option, counted), with(counted, option),
                        new Feeding(option, owed.after(option.mana()), uses.size()));
                    used.remove(option.id());
                    continue;
                }
                Owed own = Owed.parse("{" + feedOf(option) + "}");
                var fed = new HashSet<String>();
                for (Option feeder : options) {
                    // One mana only: Eldrazi Temple's {C}{C} can't pay for another land's ability.
                    if (feeder.ability() != null && feeder.mana().size() == 1 && feedOf(feeder) == null && !feeder.id().equals(option.id())
                            && !used.contains(feeder.id()) && own.after(feeder.mana()).paid()
                            && fed.add(feeder.like() + "|" + feeder.color() + feeder.mana())) {
                        take(owed, used, uses, price, new Use(option, List.of(feeder)), counted, null);
                    }
                }
            }
        }

        private void take(Owed owed, Set<String> used, List<Use> uses, int price, Use use, Set<Color> counted, Feeding feeding) {
            used.add(use.option().id());
            use.feeders().forEach(f -> used.add(f.id()));
            uses.add(use);
            // What feeds another land doesn't pay for the spell, so its color isn't counted.
            visit(owed.after(use.option().mana()), used, uses,
                price + use.option().price() + use.feeders().stream().mapToInt(Option::price).sum()
                    + (feeding == null ? REPEAT * repeats(use.option(), counted) : 0),
                feeding == null ? with(counted, use.option()) : counted, feeding);
            uses.remove(uses.size() - 1);
            used.remove(use.option().id());
            use.feeders().forEach(f -> used.remove(f.id()));
        }

        /** One color less counts for more than any life, counter or creature. */
        private static final int REPEAT = 1_000;

        /** How much of this mana adds no new color to a spell that counts them. */
        private static int repeats(Option option, Set<Color> counted) {
            return counted == null ? 0 : option.mana().size()
                - (int) option.mana().stream().distinct().filter(c -> c != Color.C && !counted.contains(c)).count();
        }

        private static Set<Color> with(Set<Color> counted, Option option) {
            if (counted == null) {
                return null;
            }
            var more = new HashSet<>(counted);
            more.addAll(option.mana());
            return more;
        }

        private static boolean spellOnly(Option option) {
            return option.ability() != null && option.ability().text().endsWith(THIS_SPELL_ONLY);
        }

        private static String feedOf(Option option) {
            return option.ability() == null ? null : option.ability().feed();
        }
    }
}
