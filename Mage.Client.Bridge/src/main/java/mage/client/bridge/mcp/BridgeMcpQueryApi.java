package mage.client.bridge.mcp;

import mage.client.bridge.processor.BridgePublishedGameState;
import mage.client.bridge.processor.BridgePublishedLogEntry;
import mage.client.bridge.processor.BridgePublishedQuerySnapshot;
import mage.client.bridge.processor.BridgePublishedQueryState;
import mage.client.bridge.processor.BridgePublishedTransition;
import mage.client.bridge.tools.ActionResult;
import mage.client.bridge.tools.GetGameHistoryTool;
import mage.client.bridge.tools.GetGameLogTool;
import mage.client.bridge.tools.GetGameStateTool;
import mage.client.bridge.tools.GetOracleTextTool;
import mage.game.BridgeLogEntry;
import org.apache.log4j.Logger;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

public final class BridgeMcpQueryApi {
    private final String username;
    private final Logger logger;
    private final BridgePublishedQueryState publishedQueryState;
    private final Supplier<Map<String, Object>> decklistSnapshotSupplier;
    private final Runnable awaitPublishedReadBarrier;

    public BridgeMcpQueryApi(
            String username,
            Logger logger,
            BridgePublishedQueryState publishedQueryState,
            Supplier<Map<String, Object>> decklistSnapshotSupplier,
            Runnable awaitPublishedReadBarrier) {
        this.username = username;
        this.logger = logger;
        this.publishedQueryState = publishedQueryState;
        this.decklistSnapshotSupplier = decklistSnapshotSupplier;
        this.awaitPublishedReadBarrier = awaitPublishedReadBarrier;
    }

    public boolean isActionPending() {
        return snapshotForRead().actionChoices().actionPending();
    }

    public ActionResult getActionChoices(Long boardCursorParam) {
        return snapshotForRead().actionChoices().copyForRead(boardCursorParam);
    }

    public ActionResult getActionChoicesSafe(Long boardCursorParam) {
        return getActionChoices(boardCursorParam);
    }

    public GetGameLogTool.Result getGameLogChunk(int maxChars, Integer cursor) {
        BridgeGameLogSnapshot snapshot = snapshotGameLog();
        List<BridgePublishedLogEntry> allEntries = snapshot.entries();

        if (cursor != null) {
            int effectiveCursor = normalizeSnapshotCursor(snapshot, cursor);
            List<BridgePublishedLogEntry> responseEntries = allEntries.stream()
                .filter(entry -> entry.seq() >= effectiveCursor)
                .toList();

            Map<String, Integer> priorTurns = new HashMap<>();
            for (BridgePublishedLogEntry entry : allEntries) {
                if (entry.seq() >= effectiveCursor) {
                    break;
                }
                if (!entry.isBridgeEvent()) {
                    continue;
                }
                BridgeLogEntry event = entry.bridgeEvent();
                if ("BEGIN_TURN".equals(event.type())) {
                    priorTurns.merge(event.activePlayer(), 1, Integer::sum);
                }
            }

            String rendered = renderGameLogFlat(responseEntries, priorTurns);
            GetGameLogTool.Result result = buildGameLogResult(snapshot, rendered, null, maxChars);
            if (effectiveCursor != cursor) {
                result.cursor_reset = true;
            }
            return result;
        }

        String rendered = renderGameLogFlat(allEntries, Map.of());
        return buildGameLogResult(snapshot, rendered, rendered.length(), maxChars);
    }

    public GetGameLogTool.Result getGameLogSinceTurn(String player, int sinceTurn) {
        String effectivePlayer = player != null ? player : username;
        BridgeGameLogSnapshot snapshot = snapshotGameLog();
        List<BridgePublishedLogEntry> allEntries = snapshot.entries();

        String allRendered = renderGameLogFlat(allEntries, Map.of());

        Map<String, Integer> priorTurns = new HashMap<>();
        int startCursor = -1;
        for (BridgePublishedLogEntry entry : allEntries) {
            if (!entry.isBridgeEvent()) {
                continue;
            }
            BridgeLogEntry event = entry.bridgeEvent();
            if ("BEGIN_TURN".equals(event.type())) {
                int count = priorTurns.merge(event.activePlayer(), 1, Integer::sum);
                if (effectivePlayer.equals(event.activePlayer()) && count == sinceTurn) {
                    priorTurns.merge(effectivePlayer, -1, Integer::sum);
                    startCursor = entry.seq();
                    break;
                }
            }
        }

        if (startCursor >= 0) {
            int effectiveCursor = startCursor;
            List<BridgePublishedLogEntry> subset = allEntries.stream()
                .filter(entry -> entry.seq() >= effectiveCursor)
                .toList();
            GetGameLogTool.Result result = buildGameLogResult(
                    snapshot,
                    renderGameLogFlat(subset, priorTurns),
                    allRendered.length(),
                    null
            );
            result.truncated = false;
            result.since_turn = sinceTurn;
            result.since_player = effectivePlayer;
            return result;
        }

        int totalPlayerTurns = priorTurns.getOrDefault(effectivePlayer, 0);
        if (totalPlayerTurns > 0 && sinceTurn <= totalPlayerTurns) {
            GetGameLogTool.Result result = buildGameLogResult(snapshot, allRendered, allRendered.length(), null);
            result.truncated = true;
            result.since_player = effectivePlayer;
            return result;
        }

        GetGameLogTool.Result result = buildGameLogResult(snapshot, "", allRendered.length(), null);
        result.truncated = false;
        return result;
    }

    public GetGameHistoryTool.Result getGameHistory(Integer sinceTurn, Integer sinceCursor) {
        BridgeGameLogSnapshot snapshot = snapshotGameLog();
        int effectiveCursor = sinceCursor != null
            ? normalizeHistoryCursor(snapshot, sinceCursor)
            : snapshot.firstCursor();
        List<BridgeLogEntry> events = snapshot.entries().stream()
            .filter(BridgePublishedLogEntry::isBridgeEvent)
            .filter(entry -> entry.seq() >= effectiveCursor)
            .map(BridgePublishedLogEntry::bridgeEvent)
            .toList();

        if (sinceTurn != null) {
            events = events.stream()
                    .filter(e -> e.turn() >= sinceTurn)
                    .toList();
        }
        return BridgeGameLogFormatter.buildGameHistoryResult(events, snapshot.nextCursor());
    }

    public GetGameStateTool.Result getGameState(Long snapshotId) {
        return getGameState(snapshotId, null);
    }

    public GetGameStateTool.Result getGameState(Long snapshotId, Boolean includeTransitions) {
        BridgePublishedQuerySnapshot querySnapshot = snapshotForRead();
        GetGameStateTool.Result result = buildGameStateFromPublished(snapshotId, querySnapshot.gameState());
        if (!Boolean.TRUE.equals(result.available) || Boolean.TRUE.equals(result.unchanged)) {
            return result;
        }
        List<BridgePublishedTransition> history = querySnapshot.transitions();
        if (history != null && !history.isEmpty()) {
            BridgePublishedTransition latest = history.get(history.size() - 1);
            if (latest.state().snapshotId() != null
                    && latest.state().snapshotId().equals(result.snapshot_id)) {
                result.events = latest.events();
            }
            if (Boolean.TRUE.equals(includeTransitions) && snapshotId != null) {
                // snapshot_id is a content hash (BridgeCursorState), not a counter, so "ids larger than the client's"
                // picks arbitrary states. Find the client's state in the history (latest match: a hash can recur
                // when the board returns to an earlier state) and send everything published after it, in order.
                int seen = -1;
                for (int i = history.size() - 1; i >= 0; i--) {
                    if (snapshotId.equals(history.get(i).state().snapshotId())) {
                        seen = i;
                        break;
                    }
                }
                if (seen < 0) {
                    // The client's state already left the buffer: what follows is all we have, and something is lost.
                    result.transitions_truncated = true;
                    result.earliest_transition_snapshot_id = history.get(0).state().snapshotId();
                }
                var ordered = new java.util.ArrayList<Map<String, Object>>();
                for (int i = seen + 1; i < history.size(); i++) {
                    BridgePublishedTransition entry = history.get(i);
                    ordered.add(transitionToMap(entry.state(), entry.events()));
                }
                if (!ordered.isEmpty()) {
                    result.transitions = ordered;
                }
            }
        }
        return result;
    }

    private static Map<String, Object> transitionToMap(BridgePublishedGameState st, List<Map<String, Object>> events) {
        var map = new LinkedHashMap<String, Object>();
        map.put("available", true);
        map.put("snapshot_id", st.snapshotId());
        map.put("game_seq", st.gameSeq());
        map.put("turn", st.turn());
        map.put("phase", st.phase());
        map.put("step", st.step());
        map.put("active_player", st.activePlayer());
        map.put("priority_player", st.priorityPlayer());
        map.put("players", st.players());
        map.put("stack", st.stack());
        map.put("combat", st.combat());
        map.put("events", events);
        return map;
    }

    public GetGameStateTool.Result getGameState() {
        return getGameState(null);
    }

    public Map<String, Object> getMyDecklist() {
        awaitPublishedReadBarrier.run();
        return decklistSnapshotSupplier.get();
    }

    public GetOracleTextTool.Result getOracleText(
            String cardName,
            String objectId,
            String[] cardNames,
            String[] objectIds) {
        awaitPublishedReadBarrier.run();
        return BridgePublishedOracleQuery.getOracleText(
            publishedQueryState.oracleIndex(),
            cardName,
            objectId,
            cardNames,
            objectIds
        );
    }

    private BridgeGameLogSnapshot snapshotGameLog() {
        awaitPublishedReadBarrier.run();
        var gameLog = publishedQueryState.snapshot().gameLog();
        return new BridgeGameLogSnapshot(gameLog.entries(), gameLog.firstCursor(), gameLog.nextCursor());
    }

    private String renderGameLogFlat(
            List<BridgePublishedLogEntry> entries,
            Map<String, Integer> initialTurnCounts) {
        return BridgeGameLogFormatter.renderGameLogFlat(entries, initialTurnCounts);
    }

    private GetGameStateTool.Result buildGameStateFromPublished(Long snapshotId, BridgePublishedGameState snapshot) {
        if (!snapshot.available()) {
            var unavailable = new GetGameStateTool.Result();
            unavailable.available = false;
            unavailable.error = snapshot.error();
            return unavailable;
        }
        if (snapshotId != null && snapshotId.longValue() == snapshot.snapshotId().longValue()) {
            var unchanged = new GetGameStateTool.Result();
            unchanged.available = true;
            unchanged.unchanged = true;
            unchanged.snapshot_id = snapshot.snapshotId();
            return unchanged;
        }
        var state = new GetGameStateTool.Result();
        state.available = true;
        state.snapshot_id = snapshot.snapshotId();
        state.game_seq = snapshot.gameSeq();
        String step = snapshot.step() != null ? snapshot.step() : "null";
        logger.debug("[" + username + "] getGameState returning game_seq="
                + snapshot.gameSeq() + " step=" + step
                + " thread=" + Thread.currentThread().getName());
        state.turn = snapshot.turn();
        state.phase = snapshot.phase();
        state.step = snapshot.step();
        state.active_player = snapshot.activePlayer();
        state.priority_player = snapshot.priorityPlayer();
        state.players = snapshot.players();
        state.stack = snapshot.stack();
        state.combat = snapshot.combat();
        return state;
    }

    private BridgePublishedQuerySnapshot snapshotForRead() {
        awaitPublishedReadBarrier.run();
        return publishedQueryState.snapshot();
    }

    private GetGameLogTool.Result buildGameLogResult(
            BridgeGameLogSnapshot snapshot,
            String rendered,
            Integer totalLength,
            Integer maxChars) {
        return BridgeGameLogFormatter.buildGameLogResult(snapshot.nextCursor(), rendered, totalLength, maxChars);
    }

    private int normalizeSnapshotCursor(BridgeGameLogSnapshot snapshot, int requestedCursor) {
        if (requestedCursor < snapshot.firstCursor() || requestedCursor > snapshot.nextCursor()) {
            return snapshot.firstCursor();
        }
        return requestedCursor;
    }

    private int normalizeHistoryCursor(BridgeGameLogSnapshot snapshot, int requestedCursor) {
        if (requestedCursor < snapshot.firstCursor()) {
            return snapshot.firstCursor();
        }
        if (requestedCursor > snapshot.nextCursor()) {
            return snapshot.nextCursor();
        }
        return requestedCursor;
    }
}
