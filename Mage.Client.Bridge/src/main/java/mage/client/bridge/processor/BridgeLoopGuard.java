package mage.client.bridge.processor;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Magic Steve's progress-aware loop guard (2026-12-19), in place of mage-bench's fixed per-turn interaction cap.
 *
 * The cap answered every prompt after the 25th of a turn with its default, so two of Steve's busy Eldrazi turns ended
 * without combat (game 2026-12-19_23-42-03) and nothing in his record said so. This guard instead:
 *  - keeps a bounded window of recent prompt fingerprints within one step; a fingerprint seen {@code repeatLimit}
 *    times there is a loop, whether it repeats (A A A) or cycles (A B A B);
 *  - treats a new fingerprint or a new step as progress;
 *  - reports interaction volume as a diagnostic only;
 *  - answers one looping prompt at a time, within a recovery budget, and declares the game stalled when the budget
 *    runs out instead of manufacturing more play;
 *  - records every bridge answer as an intervention with its evidence, what was sent and what followed, for Steve's
 *    record (actor "bridge", never Steve).
 *
 * It holds no XMage types, so it can be tested on its own. Not thread-safe: the bridge's processor thread owns it.
 */
public final class BridgeLoopGuard {

    public enum Kind { NONE, INTERVENE, STALLED }

    /** What the guard concluded about one prompt. */
    public static final class Verdict {
        public final Kind kind;
        public final String reason;
        public final Map<String, Object> evidence;

        Verdict(Kind kind, String reason, Map<String, Object> evidence) {
            this.kind = kind;
            this.reason = reason;
            this.evidence = evidence;
        }

        static final Verdict NONE = new Verdict(Kind.NONE, null, Map.of());
    }

    /** One prompt as the guard sees it. {@code fingerprint} comes from {@link BridgeLoopFingerprint}. */
    public static final class Observation {
        public final int gameSeq;
        public final int turn;
        public final String step;
        public final String method;
        public final String message;
        public final String fingerprint;
        public final String summary;

        public Observation(int gameSeq, int turn, String step, String method, String message, String fingerprint, String summary) {
            this.gameSeq = gameSeq;
            this.turn = turn;
            this.step = step == null ? "" : step;
            this.method = method == null ? "" : method;
            this.message = message == null ? "" : message;
            this.fingerprint = fingerprint == null ? "" : fingerprint;
            this.summary = summary == null ? "" : summary;
        }
    }

    private final int window;
    private final int repeatLimit;
    private final int recoveryBudget;
    private final int volumeWarnEvery;
    private final String idPrefix;

    private String stepKey = null;
    private final Deque<String> recent = new ArrayDeque<>();
    private int lastSeq = Integer.MIN_VALUE;
    private int turn = Integer.MIN_VALUE;
    private int interactionsThisTurn = 0;
    private int interventionsWithoutProgress = 0;
    private final Set<String> loopFingerprints = new HashSet<>();
    private boolean stalled = false;

    private long nextId = 1;
    private String pendingOutcomeId = null;
    private final Map<String, Map<String, Object>> records = new LinkedHashMap<>();
    private final Set<String> undelivered = new LinkedHashSet<>();
    private final List<Map<String, Object>> diagnostics = new ArrayList<>();
    private Consumer<Map<String, Object>> listener = null;

    public BridgeLoopGuard() {
        this(32, 8, 3, 50, "bi");
    }

    public BridgeLoopGuard(int window, int repeatLimit, int recoveryBudget, int volumeWarnEvery, String idPrefix) {
        this.window = Math.max(4, window);
        this.repeatLimit = Math.max(3, repeatLimit);
        this.recoveryBudget = Math.max(1, recoveryBudget);
        this.volumeWarnEvery = Math.max(10, volumeWarnEvery);
        this.idPrefix = idPrefix == null || idPrefix.isBlank() ? "bi" : idPrefix;
    }

    /** Called with a copy of every record as it is created or updated (the bridge writes these to its log). */
    public void setListener(Consumer<Map<String, Object>> listener) {
        this.listener = listener;
    }

    private void notifyRecord(String id) {
        Map<String, Object> rec = records.get(id);
        if (listener != null && rec != null) {
            try {
                listener.accept(new LinkedHashMap<>(rec));
            } catch (RuntimeException ignored) {
                // Logging must never change play.
            }
        }
    }

    public boolean stalled() {
        return stalled;
    }

    public int interactionsThisTurn() {
        return interactionsThisTurn;
    }

    /**
     * Sees one prompt before it is answered. The same game sequence number seen again (the pass loop stops on a
     * prompt and Steve then answers it) counts once.
     */
    public Verdict observe(Observation o) {
        if (stalled) {
            return new Verdict(Kind.STALLED, "loop_unresolved", Map.of("interventions_without_progress", interventionsWithoutProgress));
        }
        if (o.gameSeq == lastSeq) {
            return Verdict.NONE;
        }
        lastSeq = o.gameSeq;
        if (o.turn != turn) {
            turn = o.turn;
            interactionsThisTurn = 0;
        }
        interactionsThisTurn++;
        if (interactionsThisTurn % volumeWarnEvery == 0) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("kind", "interaction_volume");
            d.put("actor", "bridge");
            d.put("turn", o.turn);
            d.put("step", o.step);
            d.put("interactions_this_turn", interactionsThisTurn);
            d.put("note", "Many interactions this turn; diagnostic only, nothing was answered for Steve.");
            diagnostics.add(d);
        }

        String key = o.turn + "|" + o.step;
        boolean stepChanged = !key.equals(stepKey);
        if (stepChanged) {
            stepKey = key;
            recent.clear();
        }
        boolean seen = recent.contains(o.fingerprint);
        if (pendingOutcomeId != null) {
            Map<String, Object> rec = records.get(pendingOutcomeId);
            if (rec != null) {
                rec.put("outcome", stepChanged || !seen ? "advanced" : "no_progress");
                rec.put("outcome_fingerprint", o.fingerprint);
                rec.put("outcome_prompt", o.method + ": " + o.message);
                undelivered.add(pendingOutcomeId);
                notifyRecord(pendingOutcomeId);
            }
            pendingOutcomeId = null;
        }
        if (stepChanged || !seen) {
            interventionsWithoutProgress = 0;
            loopFingerprints.clear();
        }
        recent.addLast(o.fingerprint);
        while (recent.size() > window) {
            recent.removeFirst();
        }

        int occurrences = 0;
        for (String fp : recent) {
            if (fp.equals(o.fingerprint)) {
                occurrences++;
            }
        }
        boolean established = interventionsWithoutProgress > 0 && loopFingerprints.contains(o.fingerprint);
        if (occurrences < repeatLimit && !established) {
            return Verdict.NONE;
        }

        List<String> tail = tailFromNthLastOccurrence(o.fingerprint, Math.min(occurrences, repeatLimit));
        Set<String> cycle = new LinkedHashSet<>(tail);
        loopFingerprints.addAll(cycle);
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("occurrences_in_window", occurrences);
        evidence.put("window", recent.size());
        evidence.put("cycle_length", cycle.size());
        evidence.put("interventions_without_progress", interventionsWithoutProgress);
        evidence.put("recovery_budget", recoveryBudget);
        if (interventionsWithoutProgress >= recoveryBudget) {
            stalled = true;
            return new Verdict(Kind.STALLED, "loop_unresolved", evidence);
        }
        interventionsWithoutProgress++;
        return new Verdict(Kind.INTERVENE, cycle.size() == 1 ? "loop_repeat" : "loop_cycle", evidence);
    }

    private List<String> tailFromNthLastOccurrence(String fingerprint, int n) {
        List<String> items = new ArrayList<>(recent);
        int found = 0;
        for (int i = items.size() - 1; i >= 0; i--) {
            if (items.get(i).equals(fingerprint) && ++found == n) {
                return items.subList(i, items.size());
            }
        }
        return items;
    }

    /**
     * Records something the bridge answered for Steve. Its outcome is filled in when the next prompt is observed (or
     * the game ends). Returns the intervention's id.
     */
    public String recordIntervention(Observation o, String reasonCode, String responseSent, Map<String, Object> evidence) {
        String id = idPrefix + "-" + (nextId++);
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("id", id);
        rec.put("actor", "bridge");
        rec.put("at", System.currentTimeMillis());
        rec.put("game_seq", o == null ? null : o.gameSeq);
        rec.put("turn", o == null ? null : o.turn);
        rec.put("step", o == null ? null : o.step);
        rec.put("prompt", o == null ? null : o.method);
        rec.put("message", o == null ? null : o.message);
        rec.put("reason_code", reasonCode);
        rec.put("trigger_fingerprint", o == null ? null : o.fingerprint);
        rec.put("fingerprint_summary", o == null ? null : o.summary);
        rec.put("evidence", evidence == null ? Map.of() : new LinkedHashMap<>(evidence));
        rec.put("response_sent", responseSent);
        rec.put("outcome", "pending");
        records.put(id, rec);
        undelivered.add(id);
        pendingOutcomeId = id;
        notifyRecord(id);
        return id;
    }

    /** The guard gave up: the game is reported stalled and nothing more is answered. */
    public String recordStall(Observation o, Map<String, Object> evidence) {
        stalled = true;
        String id = recordIntervention(o, "loop_unresolved", "none: the bridge stopped answering and reported the game stalled", evidence);
        records.get(id).put("outcome", "stalled");
        pendingOutcomeId = null;
        notifyRecord(id);
        return id;
    }

    /** The game ended: an intervention still waiting for its outcome gets "game_over". */
    public void gameOver() {
        if (pendingOutcomeId != null) {
            Map<String, Object> rec = records.get(pendingOutcomeId);
            if (rec != null && "pending".equals(rec.get("outcome"))) {
                rec.put("outcome", "game_over");
                undelivered.add(pendingOutcomeId);
                notifyRecord(pendingOutcomeId);
            }
            pendingOutcomeId = null;
        }
    }

    /** New or changed intervention records since the last drain, oldest first. The server keeps the latest per id. */
    public List<Map<String, Object>> drainInterventions() {
        if (undelivered.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Iterator<String> it = undelivered.iterator(); it.hasNext(); ) {
            Map<String, Object> rec = records.get(it.next());
            if (rec != null) {
                out.add(new LinkedHashMap<>(rec));
            }
            it.remove();
        }
        return out;
    }

    public List<Map<String, Object>> drainDiagnostics() {
        if (diagnostics.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> out = new ArrayList<>(diagnostics);
        diagnostics.clear();
        return out;
    }

    /** A record as it stands now (for the bridge log). */
    public Map<String, Object> record(String id) {
        Map<String, Object> rec = records.get(id);
        return rec == null ? null : new LinkedHashMap<>(rec);
    }
}
