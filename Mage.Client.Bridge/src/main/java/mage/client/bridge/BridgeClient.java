package mage.client.bridge;

import mage.cards.decks.DeckCardInfo;
import mage.cards.decks.DeckCardLists;
import mage.cards.repository.CardScanner;
import mage.constants.MatchBufferTime;
import mage.constants.MatchTimeLimit;
import mage.constants.MultiplayerAttackOption;
import mage.constants.RangeOfInfluence;
import mage.constants.SkillLevel;
import mage.constants.TableState;
import mage.game.match.MatchOptions;
import mage.players.PlayerType;
import mage.players.net.UserData;
import mage.players.net.UserGroup;
import mage.players.net.UserSkipPrioritySteps;
import mage.remote.Connection;
import mage.remote.MageRemoteException;
import mage.remote.Session;
import mage.remote.SessionImpl;
import mage.view.SeatView;
import mage.view.TableView;
import org.apache.log4j.Logger;

import java.util.Collection;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Main entry point for the bridge XMage client.
 *
 * This client connects to an XMage server and exposes the bridge MCP server
 * over HTTP for external control.
 *
 * Higher-level player roles such as pilot, replay, and the Python-side
 * sleepwalker are not Java bridge personalities; they are Python processes
 * layered on top of this bridge JVM.
 *
 * Usage:
 *   java -jar mage-client-bridge.jar --server localhost --port 17171 --username bot1
 *
 * Or via system properties:
 *   -Dxmage.bridge.server=localhost
 *   -Dxmage.bridge.port=17171
 *   -Dxmage.bridge.username=bot1
 *   -Dxmage.bridge.password=
 */
public class BridgeClient {

    private static final Logger logger = Logger.getLogger(BridgeClient.class);
    private static final int TABLE_POLL_INTERVAL_MS = 1000;
    private static final int TABLE_POLL_TIMEOUT_MS = 60000;
    private static final int PING_INTERVAL_MS = 20000; // 20 seconds, same as normal client
    private static final int MAX_RECONNECT_ATTEMPTS = 5;
    private static final int[] RECONNECT_BACKOFF_MS = {2000, 4000, 8000, 16000, 30000};
    private static final String DECK_NAME_PREFIX = "NAME:";
    private static final String DECK_AUTHOR_PREFIX = "AUTHOR:";
    private static final String DECK_LAYOUT_PREFIX = "LAYOUT ";
    private static final Pattern DCK_CARD_LINE_PATTERN = Pattern.compile(
        "^(SB:)?\\s*(\\d+)\\s*\\[([^]:]+):([^]:]+)\\]\\s*(.*)\\s*$"
    );

    public static void main(String[] args) throws Exception {
        String server = getStringSetting(args, "--server", "xmage.bridge.server", "localhost");
        int port = getIntSetting(args, "--port", "xmage.bridge.port", 17171);
        String username = getStringSetting(
            args, "--username", "xmage.bridge.username", "bridge-" + System.currentTimeMillis()
        );
        String password = getStringSetting(args, "--password", "xmage.bridge.password", "");

        boolean keepAlive = Boolean.getBoolean("xmage.bridge.keepAlive");

        logger.info("Starting in SLEEPWALKER mode (MCP server on HTTP)");

        // Log class file timestamp to verify build freshness
        try {
            java.net.URL classUrl = BridgeClient.class.getResource("BridgeClient.class");
            if (classUrl != null && "file".equals(classUrl.getProtocol())) {
                long mtime = new java.io.File(classUrl.toURI()).lastModified();
                logger.info("Build: " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date(mtime)));
            }
        } catch (Exception ignored) {}

        logger.info("Starting bridge client: " + username + "@" + server + ":" + port);

        // Skip bulk card scanning — CardRepository.findCard() lazily loads
        // individual cards on demand from ExpansionSet definitions. This avoids
        // loading all ~30K card classes at startup.
        CardScanner.scanned = true;

        BridgeMageClient client = new BridgeMageClient(username);
        Session session = new SessionImpl(client);
        client.setSession(session);

        BridgeCallbackHandler callbackHandler = client.getCallbackHandler();
        callbackHandler.setKeepAliveAfterGame(keepAlive);
        String errorLogPath = System.getProperty("xmage.bridge.errorlog");
        if (errorLogPath != null && !errorLogPath.isEmpty()) {
            callbackHandler.setErrorLogPath(errorLogPath);
        }
        String bridgeLogPath = System.getProperty("xmage.bridge.bridgelog");
        if (bridgeLogPath != null && !bridgeLogPath.isEmpty()) {
            callbackHandler.setBridgeLogPath(bridgeLogPath);
        }
        Integer maxInteractions = getOptionalIntProperty("xmage.bridge.maxInteractionsPerTurn");
        if (maxInteractions != null) {
            callbackHandler.setMaxInteractionsPerTurn(maxInteractions);
        }

        Connection connection = new Connection();
        connection.setHost(server);
        connection.setPort(port);
        connection.setUsername(username);
        connection.setPassword(password);
        connection.setProxyType(Connection.ProxyType.NONE);
        connection.setSocketWriteTimeout(30000);   // 30s (default 10s too short for large game states)
        connection.setNumberOfCallRetries(3);      // JBoss default (default 1 fails on transient errors)

        UserData userData = new UserData(
                UserGroup.PLAYER,
                0, // avatarId
                handRequestsAllowed(), // allowRequestShowHandCards: off, or any seat or watcher could see this hand
                false, // confirmEmptyManaPool — suppress "mana left in pool" GAME_ASK prompts
                prioritySteps(),
                "world", // flagName
                false, // askMoveToGraveOrder
                true, // manaPoolAutomatic
                true, // manaPoolAutomaticRestricted
                false, // passPriorityCast
                false, // passPriorityActivation
                true, // autoOrderTrigger
                1, // autoTargetLevel
                true, // useSameSettingsForReplacementEffects
                false, // useFirstManaAbility
                "" // userIdStr
        );
        connection.setUserData(userData);

        // Before connecting: XMage offers an unfinished game the moment a player's name comes back.
        String onlyTable = System.getProperty("xmage.bridge.tableId");
        if (!keepAlive && onlyTable != null) {
            callbackHandler.playOnlyAt(UUID.fromString(onlyTable));
        } else if (!keepAlive && "bridge".equalsIgnoreCase(getStringSetting(args, "--opponent-type", "xmage.bridge.opponentType", "cpu"))) {
            callbackHandler.playOnlyAt(null);
        }

        logger.info("Connecting to server...");
        if (!session.connectStart(connection)) {
            logger.error("Failed to connect: " + session.getLastError());
            System.exit(1);
        }

        logger.info("Connected! Looking for tables to join...");

        // Try to join a table and start the match
        UUID roomId = session.getMainRoomId();
        if (roomId == null) {
            logger.error("Failed to get main room ID");
            session.connectStop(false, false);
            System.exit(1);
        }

        // In keepAlive mode, skip initial deck load and table join — the join_table
        // MCP tool handles the game lifecycle.
        if (keepAlive) {
            logger.info("keepAlive mode: skipping initial table join (join_table tool will drive game lifecycle)");
        } else {
            String deckPath = getStringSetting(args, "--deck", "xmage.bridge.deck", null);
            DeckCardLists deck = loadDeck(deckPath);
            callbackHandler.setDeckList(deck);

            String opponentDeckPath = getStringSetting(args, "--opponent-deck", "xmage.bridge.opponentDeck", null);
            // Magic Steve (Steve vs. Steven): host a table with two human seats for two bridges.
            String opponentType = getStringSetting(args, "--opponent-type", "xmage.bridge.opponentType", "cpu");
            boolean creatingTable = "bridge".equalsIgnoreCase(opponentType) || (opponentDeckPath != null && !opponentDeckPath.isBlank());
            if (creatingTable) {
                removeLeftoverTables(session, roomId, username);
            }
            if ("bridge".equalsIgnoreCase(opponentType)) {
                String gameType = getStringSetting(args, "--game-type", "xmage.bridge.gameType", "Two Player Duel");
                String deckType = getStringSetting(args, "--deck-type", "xmage.bridge.deckType", "Constructed - Freeform");
                UUID tableId = hostBridgeMatch(session, roomId, username, deck, gameType, deckType);
                if (tableId == null) {
                    logger.error("Failed to host a bridge match");
                    session.connectStop(false, false);
                    System.exit(1);
                }
                callbackHandler.setOwnedTable(roomId, tableId);
            } else if (opponentDeckPath != null && !opponentDeckPath.isBlank()) {
                String opponentName = getStringSetting(args, "--opponent-name", "xmage.bridge.opponentName", "Mage");
                String gameType = getStringSetting(args, "--game-type", "xmage.bridge.gameType", "Two Player Duel");
                String deckType = getStringSetting(args, "--deck-type", "xmage.bridge.deckType", "Constructed - Freeform");
                DeckCardLists opponentDeck = loadDeck(opponentDeckPath);
                UUID tableId = createAndStartCpuMatch(session, roomId, username, deck, opponentName, opponentDeck, gameType, deckType);
                if (tableId == null) {
                    logger.error("Failed to create and start headless CPU match");
                    session.connectStop(false, false);
                    System.exit(1);
                }
                callbackHandler.setOwnedTable(roomId, tableId);
                logger.info("Started headless CPU match on table " + tableId);
            } else {
                String tableIdProp = System.getProperty("xmage.bridge.tableId");
                UUID targetTableId = tableIdProp != null ? UUID.fromString(tableIdProp) : null;
                UUID tableId = tryJoinTable(session, roomId, username, deck, targetTableId);
                if (tableId == null) {
                    logger.error("Failed to join any table within timeout");
                    session.connectStop(false, false);
                    System.exit(1);
                }

                logger.info("Joined table, waiting for game to start (table creator will start match)...");
            }
        }

        // Set up JoinHandler so the join_table MCP tool can trigger table joining
        if (keepAlive) {
            callbackHandler.setJoinHandler((deckPath, targetTableId) -> {
                DeckCardLists d = loadDeck(deckPath);
                return tryJoinTable(session, roomId, username, d, targetTableId);
            });
        }

        // Start MCP server on HTTP
        int mcpPort = getIntProperty("xmage.bridge.mcpPort", 0);
        if (mcpPort == 0) {
            logger.error("xmage.bridge.mcpPort system property is required for bridge MCP mode");
            System.exit(1);
        }
        logger.info("Starting MCP HTTP server on port " + mcpPort + "...");
        McpServer mcpServer = new McpServer(client, keepAlive);

        // Run MCP server in separate thread so we can monitor client state
        Thread.ofVirtual().name("MCP-Server").start(() -> mcpServer.start(mcpPort));

        // In keepAlive mode, stdin is the lifecycle signal — when the Python
        // side closes stdin, we shut down. In non-keepAlive mode, we watch
        // client.isRunning() (game over) instead.
        java.util.concurrent.atomic.AtomicBoolean stdinClosed = new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread.ofVirtual().name("MCP-Stdin-Watcher").start(() -> {
            try {
                for (int nextByte = System.in.read(); nextByte != -1; nextByte = System.in.read()) {
                    continue;
                }
            } catch (IOException ignored) {
            }
            stdinClosed.set(true);
        });

        int reconnectAttempts = 0;
        outer:
        while (true) {
            long lastPingTime = System.currentTimeMillis();
            while (keepAlive ? !stdinClosed.get() : client.isRunning()) {
                try {
                    Thread.sleep(1000);
                    long now = System.currentTimeMillis();
                    if (now - lastPingTime >= PING_INTERVAL_MS) {
                        session.ping();
                        lastPingTime = now;
                    }
                } catch (InterruptedException e) {
                    logger.info("Interrupted, stopping...");
                    client.stop();
                    mcpServer.stop();
                    break outer;
                }
            }

            if (keepAlive) {
                logger.info("Stdin closed (keepAlive mode), shutting down");
                break;
            }

            // Client stopped — check if we should reconnect
            if (client.isReconnectable() && reconnectAttempts < MAX_RECONNECT_ATTEMPTS) {
                String oldSessionId = session.getSessionId();
                logger.info("Connection lost — attempting reconnection (session=" + oldSessionId + ")");
                session.setRestoreSessionId(oldSessionId);
                client.suppressDisconnectCallbacks(true);

                boolean reconnected = false;
                for (int i = reconnectAttempts; i < MAX_RECONNECT_ATTEMPTS; i++) {
                    int backoffMs = RECONNECT_BACKOFF_MS[i];
                    logger.info("Reconnect attempt " + (i + 1) + "/" + MAX_RECONNECT_ATTEMPTS + " in " + backoffMs + "ms...");
                    try {
                        Thread.sleep(backoffMs);
                    } catch (InterruptedException e) {
                        logger.info("Interrupted during reconnect backoff");
                        break;
                    }
                    if (session.connectStart(connection)) {
                        logger.info("Reconnected successfully on attempt " + (i + 1));
                        client.suppressDisconnectCallbacks(false);
                        client.setRunning(true);
                        reconnectAttempts = 0;
                        reconnected = true;
                        continue outer;
                    }
                    logger.warn("Reconnect attempt " + (i + 1) + " failed: " + session.getLastError());
                    reconnectAttempts = i + 1;
                }

                client.suppressDisconnectCallbacks(false);
                if (!reconnected) {
                    logger.error("All " + MAX_RECONNECT_ATTEMPTS + " reconnect attempts failed — giving up");
                    break;
                }
            } else {
                // Game ended — wait for stdin to close (replay client
                // disconnect) before stopping the MCP server, so
                // in-flight tool calls (get_game_history, concede) can
                // complete cleanly.
                logger.info("Game ended, waiting for replay client to disconnect...");
                while (!stdinClosed.get()) {
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
                logger.info("Replay client disconnected, shutting down MCP server...");
                break;
            }
        }
        mcpServer.stop();

        logger.info("Disconnecting...");
        session.connectStop(false, false);
        logger.info("Done.");
    }

    /**
     * Removes unfinished tables this username still owns from an earlier bridge (a game stopped or a bridge that died).
     * XMage keeps such a game running with its CPU seats and hands it to the next session with the same name, so the
     * new bridge would play the old game while its own table waited (2026-12-23); enough of them ran the server out of
     * heap. Removing a table ends its game.
     */
    private static void removeLeftoverTables(Session session, UUID roomId, String username) {
        try {
            Collection<TableView> tables = session.getTables(roomId);
            if (tables == null) {
                return;
            }
            for (TableView table : tables) {
                if (username.equals(table.getControllerName()) && table.getTableState() != TableState.FINISHED) {
                    boolean removed = session.removeTable(roomId, table.getTableId());
                    logger.info((removed ? "Removed" : "Could not remove") + " leftover table " + table.getTableId()
                        + " (" + table.getTableState() + ")");
                }
            }
        } catch (Exception e) {
            logger.warn("Could not check for leftover tables: " + e.getMessage());
        }
    }

    private static String[] splitSetting(String value) {
        if (value == null || value.isBlank()) {
            return new String[0];
        }
        return java.util.Arrays.stream(value.split("\\|")).map(String::trim).filter(v -> !v.isEmpty()).toArray(String[]::new);
    }

    /** Whether other people may ask to see this seat's hand. Off unless a spectator client needs it. */
    public static boolean handRequestsAllowed() {
        return Boolean.getBoolean("xmage.bridge.allowHandRequests");
    }

    /** The table every bridge match uses: so many player seats (each its own bridge), then so many XMage bots. */
    static MatchOptions tableOptions(String name, String gameType, String deckType, int players, int bots) {
        if (players < 1 || bots < 0 || players + bots < 2 || players + bots > 4) {
            throw new IllegalArgumentException("A table seats 2 to 4, not " + players + " players and " + bots + " bots");
        }
        MatchOptions options = new MatchOptions(name, gameType, players + bots > 2);
        for (int i = 0; i < players; i++) {
            options.getPlayerTypes().add(PlayerType.HUMAN);
        }
        for (int i = 0; i < bots; i++) {
            options.getPlayerTypes().add(PlayerType.COMPUTER_MAD);
        }
        options.setDeckType(deckType);
        options.setAttackOption(MultiplayerAttackOption.MULTIPLE);
        options.setRange(RangeOfInfluence.ALL);
        options.setWinsNeeded(1);
        options.setMatchTimeLimit(MatchTimeLimit.NONE);
        options.setMatchBufferTime(MatchBufferTime.NONE);
        options.setFreeMulligans(gameType.toLowerCase().contains("commander") ? 1 : 0);
        options.setSkillLevel(SkillLevel.CASUAL);
        options.setRollbackTurnsAllowed(true);
        options.setQuitRatio(100);
        options.setMinimumRating(0);
        options.setSpectatorsAllowed(true);
        return options;
    }

    private static boolean seatBots(Session session, UUID roomId, UUID tableId, String[] decks, String[] names) throws Exception {
        for (int i = 0; i < decks.length; i++) {
            String name = i < names.length && !names[i].isBlank() ? names[i] : "Mage" + (i + 2);
            if (!session.joinTable(roomId, tableId, name, PlayerType.COMPUTER_MAD, 1, loadDeck(decks[i]), "")) {
                logger.error("Failed to join pod CPU seat as " + name + " with " + decks[i]);
                return false;
            }
        }
        return true;
    }

    private static UUID createAndStartCpuMatch(
            Session session,
            UUID roomId,
            String username,
            DeckCardLists deck,
            String opponentName,
            DeckCardLists opponentDeck,
            String gameType,
            String deckType
    ) {
        try {
            // Magic Steve (four-player Commander): -Dxmage.bridge.podDecks lists the other bots' deck files, separated by
            // '|', and -Dxmage.bridge.podNames their names. Without them this is the one-opponent match it always was.
            String[] podDecks = splitSetting(System.getProperty("xmage.bridge.podDecks", ""));
            String[] podNames = splitSetting(System.getProperty("xmage.bridge.podNames", ""));
            boolean pod = podDecks.length > 0;
            MatchOptions options = tableOptions(pod ? "Steve Pod" : "Headless Match", gameType, deckType, 1, podDecks.length + 1);

            TableView table = session.createTable(roomId, options);
            if (table == null) {
                logger.error("createTable returned null");
                return null;
            }
            UUID tableId = table.getTableId();
            logger.info("Created headless table " + tableId + " (" + gameType + " / " + deckType + ")");

            if (!session.joinTable(roomId, tableId, username, PlayerType.HUMAN, 1, deck, "")) {
                logger.error("Failed to join human seat as " + username);
                return null;
            }
            if (!session.joinTable(roomId, tableId, opponentName, PlayerType.COMPUTER_MAD, 1, opponentDeck, "")) {
                logger.error("Failed to join CPU seat as " + opponentName);
                return null;
            }
            if (!seatBots(session, roomId, tableId, podDecks, podNames)) {
                return null;
            }
            if (!session.startMatch(roomId, tableId)) {
                logger.error("startMatch returned false for table " + tableId);
                return null;
            }
            return tableId;
        } catch (Exception e) {
            logger.error("Error creating headless CPU match: " + e.getMessage(), e);
            return null;
        }
    }

    /**
     * Magic Steve: creates a table for several bridges, joins the first seat, and starts the match once every seat is
     * taken (mage-bench's observer does the same for its pilots). Prints the table id for the launcher, which then starts
     * the other bridges with -Dxmage.bridge.tableId. -Dxmage.bridge.playerSeats is how many bridges sit down, this one
     * included (2 unless told); podDecks and podNames add XMage bots, which this bridge seats itself.
     */
    private static UUID hostBridgeMatch(Session session, UUID roomId, String username, DeckCardLists deck,
                                        String gameType, String deckType) {
        try {
            String[] podDecks = splitSetting(System.getProperty("xmage.bridge.podDecks", ""));
            String[] podNames = splitSetting(System.getProperty("xmage.bridge.podNames", ""));
            int players = Integer.getInteger("xmage.bridge.playerSeats", 2);
            MatchOptions options = tableOptions("Bridge Table", gameType, deckType, players, podDecks.length);
            TableView table = session.createTable(roomId, options);
            if (table == null) {
                logger.error("createTable returned null");
                return null;
            }
            UUID tableId = table.getTableId();
            if (!session.joinTable(roomId, tableId, username, PlayerType.HUMAN, 1, deck, "")) {
                logger.error("Failed to join the host seat as " + username);
                return null;
            }
            if (!seatBots(session, roomId, tableId, podDecks, podNames)) {
                session.removeTable(roomId, tableId);
                return null;
            }
            logger.info("Hosting bridge table " + tableId + " for " + players + " bridges and " + podDecks.length + " bots");
            System.out.println("STEVE_BRIDGE_TABLE " + tableId);
            System.out.flush();
            Thread starter = new Thread(() -> {
                long deadline = System.currentTimeMillis() + 600_000L;
                while (System.currentTimeMillis() < deadline) {
                    try {
                        Collection<TableView> tables = session.getTables(roomId);
                        if (tables != null) {
                            for (TableView tv : tables) {
                                if (tableId.equals(tv.getTableId()) && tv.getTableState() == TableState.READY_TO_START) {
                                    boolean started = session.startMatch(roomId, tableId);
                                    logger.info("Every seat joined; startMatch=" + started + " for table " + tableId);
                                    System.out.println((started ? "STEVE_BRIDGE_MATCH_STARTED " : "STEVE_BRIDGE_MATCH_FAILED ") + tableId);
                                    System.out.flush();
                                    return;
                                }
                            }
                        }
                        Thread.sleep(TABLE_POLL_INTERVAL_MS);
                    } catch (InterruptedException e) {
                        return;
                    } catch (Exception e) {
                        logger.warn("Error polling the bridge table: " + e.getMessage());
                    }
                }
                logger.error("Timed out waiting for the other bridges to join table " + tableId);
                System.out.println("STEVE_BRIDGE_MATCH_TIMEOUT " + tableId);
                System.out.flush();
            }, "Steve-Bridge-MatchStarter");
            starter.setDaemon(true);
            starter.start();
            return tableId;
        } catch (Exception e) {
            logger.error("Error hosting a bridge match: " + e.getMessage(), e);
            return null;
        }
    }

    private static UUID tryJoinTable(Session session, UUID roomId, String username, DeckCardLists deck, UUID targetTableId) {
        long startTime = System.currentTimeMillis();

        while (System.currentTimeMillis() - startTime < TABLE_POLL_TIMEOUT_MS) {
            try {
                Collection<TableView> tables = session.getTables(roomId);
                if (tables != null) {
                    for (TableView table : tables) {
                        if (table.getTableState() == TableState.WAITING) {
                            // If a target table is specified, only try that one
                            if (targetTableId != null && !targetTableId.equals(table.getTableId())) {
                                continue;
                            }
                            // Check for empty human seats
                            for (SeatView seat : table.getSeats()) {
                                if (seat.getPlayerType() == PlayerType.HUMAN &&
                                    (seat.getPlayerId() == null || seat.getPlayerName().isEmpty())) {
                                    logger.info("Found table with open seat: " + table.getTableId() + " (" + table.getTableName() + ")");
                                    if (session.joinTable(roomId, table.getTableId(), username, PlayerType.HUMAN, 1, deck, "")) {
                                        logger.info("Successfully joined table " + table.getTableId());
                                        return table.getTableId();
                                    } else {
                                        logger.warn("Failed to join table " + table.getTableId() + ", trying another...");
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (MageRemoteException e) {
                logger.warn("Error getting tables: " + e.getMessage());
            }

            try {
                Thread.sleep(TABLE_POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                break;
            }
        }

        return null;
    }

    public static DeckCardLists loadDeck(String deckPath) {
        if (deckPath == null || deckPath.isBlank()) {
            throw new IllegalArgumentException("Bridge deck path is required");
        }

        java.io.File deckFile = new java.io.File(deckPath);
        if (!deckFile.exists()) {
            throw new IllegalArgumentException("Deck file not found: " + deckPath);
        }
        if (!deckFile.isFile()) {
            throw new IllegalArgumentException("Deck path is not a file: " + deckPath);
        }

        // Parse deck file directly without needing CardRepository.
        // Accept the standard XMage .dck metadata/header lines plus deck card rows.
        DeckCardLists deck = new DeckCardLists();

        try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.FileReader(deckFile))) {
            String rawLine;
            int lineNumber = 0;
            while ((rawLine = reader.readLine()) != null) {
                lineNumber++;
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) {
                    continue;
                }

                if (line.startsWith(DECK_NAME_PREFIX)) {
                    deck.setName(line.substring(DECK_NAME_PREFIX.length()));
                    continue;
                }
                if (line.startsWith(DECK_AUTHOR_PREFIX)) {
                    deck.setAuthor(line.substring(DECK_AUTHOR_PREFIX.length()));
                    continue;
                }
                if (line.startsWith(DECK_LAYOUT_PREFIX)) {
                    continue;
                }

                Matcher matcher = DCK_CARD_LINE_PATTERN.matcher(line);
                if (!matcher.matches()) {
                    throw new IllegalArgumentException(
                        "Invalid deck line " + lineNumber + " in " + deckPath + ": " + line
                    );
                }

                boolean isSideboard = matcher.group(1) != null;
                int count = Integer.parseInt(matcher.group(2));
                String setCode = matcher.group(3);
                String cardNumber = matcher.group(4);
                String cardName = matcher.group(5).trim();

                DeckCardInfo cardInfo = new DeckCardInfo(
                    cardName, cardNumber, setCode, count
                );

                if (isSideboard) {
                    deck.getSideboard().add(cardInfo);
                } else {
                    deck.getCards().add(cardInfo);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read deck file: " + deckPath, e);
        }

        if (deck.getCards().isEmpty() && deck.getSideboard().isEmpty()) {
            throw new IllegalStateException("Deck is empty after parsing: " + deckPath);
        }

        logger.info("Loaded deck from " + deckPath + " with " +
                deck.getCards().size() + " main deck cards and " +
                deck.getSideboard().size() + " sideboard cards");
        return deck;
    }

    static String getStringSetting(String[] args, String argName, String propertyName, String defaultValue) {
        String argValue = getOptionalArg(args, argName);
        if (argValue != null) {
            return argValue;
        }

        String propertyValue = System.getProperty(propertyName);
        return propertyValue != null ? propertyValue : defaultValue;
    }

    /**
     * Where the server stops for this seat when the stack is empty. XMage's defaults leave out an opponent's end step,
     * so a seat was never offered the last moment to cast something with flash before its own turn.
     */
    static UserSkipPrioritySteps prioritySteps() {
        UserSkipPrioritySteps steps = new UserSkipPrioritySteps();
        steps.getOpponentTurn().setEndOfTurn(true);
        return steps;
    }

    static int getIntSetting(String[] args, String argName, String propertyName, int defaultValue) {
        String argValue = getOptionalArg(args, argName);
        if (argValue != null) {
            return parseIntSetting(argValue, argName);
        }
        return getIntProperty(propertyName, defaultValue);
    }

    static int getIntProperty(String propertyName, int defaultValue) {
        String value = System.getProperty(propertyName);
        return value != null ? parseIntSetting(value, "-D" + propertyName) : defaultValue;
    }

    static Integer getOptionalIntProperty(String propertyName) {
        String value = System.getProperty(propertyName);
        return value != null ? parseIntSetting(value, "-D" + propertyName) : null;
    }

    private static String getOptionalArg(String[] args, String name) {
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals(name)) {
                if (i + 1 >= args.length || args[i + 1].startsWith("--")) {
                    throw new IllegalArgumentException("Missing value for " + name);
                }
                return args[i + 1];
            }
        }
        return null;
    }

    private static int parseIntSetting(String value, String source) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer for " + source + ": " + value, e);
        }
    }

}
