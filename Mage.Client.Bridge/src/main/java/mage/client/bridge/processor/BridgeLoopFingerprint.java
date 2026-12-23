package mage.client.bridge.processor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * A prompt's fingerprint for {@link BridgeLoopGuard}: what was asked, what could be chosen, and the game state that
 * answering it could change. Two prompts with the same fingerprint offer the same thing in the same game, so seeing
 * one again means nothing has progressed.
 *
 * It includes stable ids of the offered actions and targets, mana pools, life, zone sizes, each permanent's tapped
 * state, damage, counters and attachments, the stack's object ids, combat assignments and any pending payment text.
 * It leaves out sequence numbers, timers and anything else that changes without play moving. Lightweight on purpose:
 * this summarizes the visible state, it does not model the game.
 */
public final class BridgeLoopFingerprint {

    private final TreeMap<String, String> parts = new TreeMap<>();
    private final TreeMap<String, String> permanents = new TreeMap<>();
    private final TreeMap<String, String> players = new TreeMap<>();
    private int choiceCount = 0;
    private int stackCount = 0;

    public BridgeLoopFingerprint prompt(String method, String message) {
        parts.put("prompt", nz(method) + "|" + normalize(message));
        return this;
    }

    public BridgeLoopFingerprint where(int turn, String step, String activePlayer, String priorityPlayer) {
        parts.put("where", turn + "|" + nz(step) + "|" + nz(activePlayer) + "|" + nz(priorityPlayer));
        return this;
    }

    /** Ids of what can be chosen (playable objects, legal targets, ability ids, choice keys), in any order. */
    public BridgeLoopFingerprint choices(Collection<?> ids) {
        TreeSet<String> sorted = new TreeSet<>();
        if (ids != null) {
            for (Object id : ids) {
                sorted.add(String.valueOf(id));
            }
        }
        choiceCount = sorted.size();
        parts.put("choices", String.join(",", sorted));
        return this;
    }

    /** Selection limits and flags of the prompt (min, max, required). */
    public BridgeLoopFingerprint limits(String limits) {
        parts.put("limits", nz(limits));
        return this;
    }

    public BridgeLoopFingerprint stack(Collection<?> objectIds) {
        List<String> ids = new ArrayList<>();
        if (objectIds != null) {
            for (Object id : objectIds) {
                ids.add(String.valueOf(id));
            }
        }
        stackCount = ids.size();
        parts.put("stack", String.join(",", ids));
        return this;
    }

    public BridgeLoopFingerprint combat(String assignments) {
        parts.put("combat", nz(assignments));
        return this;
    }

    /** One player's public state; {@code pool} is the mana pool as "W,U,B,R,G,C". */
    public BridgeLoopFingerprint player(String name, int life, String pool, int hand, int library, int graveyard, int exile, String counters) {
        players.put(nz(name), life + "|" + nz(pool) + "|" + hand + "|" + library + "|" + graveyard + "|" + exile + "|" + nz(counters));
        return this;
    }

    /** One permanent: tapped, damage, counters ("name:n" in any order) and attachments. */
    public BridgeLoopFingerprint permanent(Object id, boolean tapped, int damage, Collection<String> counters, Collection<?> attachments, Object attachedTo) {
        TreeSet<String> c = new TreeSet<>();
        if (counters != null) {
            c.addAll(counters);
        }
        TreeSet<String> a = new TreeSet<>();
        if (attachments != null) {
            for (Object x : attachments) {
                a.add(String.valueOf(x));
            }
        }
        permanents.put(String.valueOf(id), (tapped ? "T" : "U") + "|" + damage + "|" + String.join(",", c) + "|" + String.join(",", a) + "|" + nz(attachedTo));
        return this;
    }

    /** The full canonical text the hash is taken from. */
    public String canonical() {
        StringBuilder sb = new StringBuilder();
        parts.forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
        players.forEach((k, v) -> sb.append("player:").append(k).append('=').append(v).append('\n'));
        permanents.forEach((k, v) -> sb.append("perm:").append(k).append('=').append(v).append('\n'));
        return sb.toString();
    }

    public String hash() {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(canonical().hashCode());
        }
    }

    /** A short human summary for the record. */
    public String summary() {
        return parts.getOrDefault("prompt", "") + " · " + choiceCount + " choices · stack " + stackCount
            + " · " + permanents.size() + " permanents";
    }

    private static String nz(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** XMage puts HTML and whitespace variations in prompts; they aren't progress. */
    private static String normalize(String message) {
        if (message == null) {
            return "";
        }
        return message.replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
    }
}
