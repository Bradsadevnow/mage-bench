package mage.client.bridge.processor;

import mage.view.GameView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class BridgeInteractionState {
    private final Set<UUID> failedManaCasts = new HashSet<>();
    private UUID poolManaPayingForId = null;
    private int poolManaAttempts = 0;
    private List<BridgeManaPlanEntry> manaPlan = null;
    private Integer manaPlanAbilityIndex = null;
    private boolean manaPlanAutoTapFallback = true;
    // Magic Steve: the plan just tapped a source, so XMage may ask which of its mana abilities to use.
    private boolean manaPlanTapPending = false;
    // Magic Steve: the color the plan named for that tap ("p12:R"), or null.
    private ManaPaymentSolver.Color manaPlanColor = null;
    // Magic Steve: casts the player called off while paying. The first time costs nothing; the second waits for a new turn.
    private final Set<UUID> calledOffCasts = new HashSet<>();
    // Magic Steve: the payment under way (see ManaPaymentSolver).
    private String owedCost = null;
    private final CommanderColors commanderColors = new CommanderColors();
    private ManaPaymentSolver.Step paymentStep = null;
    // Magic Steve: the colors tapped so far for a spell that counts them (converge, sunburst), and which spell that is.
    private UUID countedFor = null;
    private final Set<ManaPaymentSolver.Color> countedColors = new HashSet<>();
    private final Map<String, Integer> paymentTries = new HashMap<>();
    /** The special payment XMage has been told about; null: none under way. */
    private Special special = null;

    /** What is still to be given for improvise, convoke or delve, and the color to name if convoke asks. */
    public record Special(AlternatePayment.Kind kind, List<UUID> left, ManaPaymentSolver.Color color) {
    }
    private int lastTurnNumber = -1;
    private int interactionsThisTurn = 0;
    private int maxInteractionsPerTurn = 25;
    // Magic Steve: progress-aware loop detection replaces the per-turn cap (see BridgeLoopGuard).
    private final BridgeLoopGuard loopGuard = new BridgeLoopGuard();

    public BridgeLoopGuard loopGuard() {
        return loopGuard;
    }

    public void setMaxInteractionsPerTurn(int maxInteractionsPerTurn) {
        this.maxInteractionsPerTurn = maxInteractionsPerTurn;
    }

    public int maxInteractionsPerTurn() {
        return maxInteractionsPerTurn;
    }

    public int interactionsThisTurn() {
        return interactionsThisTurn;
    }

    public int incrementInteractionsThisTurn() {
        interactionsThisTurn++;
        return interactionsThisTurn;
    }

    public int lastTurnNumber() {
        return lastTurnNumber;
    }

    public void advanceTurn(GameView gameView) {
        if (gameView == null) {
            return;
        }
        commanderColors.observe(gameView);
        int turn = gameView.getTurn();
        if (turn == lastTurnNumber) {
            return;
        }
        lastTurnNumber = turn;
        failedManaCasts.clear();
        calledOffCasts.clear();
        paymentTries.clear();
        interactionsThisTurn = 0;
        resetPoolManaTracking();
        clearManaPlan();
    }

    public CommanderColors commanderColors() {
        return commanderColors;
    }

    /** XMage asked for mana: what is owed, with the tap about to be made (null: not planned). */
    public void startPaymentStep(String owedCost, ManaPaymentSolver.Step step) {
        this.owedCost = owedCost;
        this.paymentStep = step;
    }

    public String owedCost() {
        return owedCost;
    }

    public ManaPaymentSolver.Step paymentStep() {
        return paymentStep;
    }

    /** The colors already spent on this spell, to be added to as it is paid. */
    public Set<ManaPaymentSolver.Color> countedColors(UUID payingForId) {
        if (!java.util.Objects.equals(payingForId, countedFor)) {
            countedColors.clear();
            countedFor = payingForId;
        }
        return countedColors;
    }

    public void endPayment() {
        owedCost = null;
        paymentStep = null;
        countedFor = null;
        countedColors.clear();
    }

    public Special special() {
        return special;
    }

    public void setSpecial(Special special) {
        this.special = special;
    }

    /** True while the same tap for the same debt hasn't been tried more than twice this turn, so a plan can't loop. */
    public boolean tryPayment(String key) {
        return paymentTries.merge(key, 1, Integer::sum) <= 2;
    }

    public boolean failedManaCast(UUID objectId) {
        return failedManaCasts.contains(objectId);
    }

    public Set<UUID> failedManaCastsSnapshot() {
        return Set.copyOf(failedManaCasts);
    }

    public void markFailedManaCast(UUID objectId) {
        if (objectId != null) {
            failedManaCasts.add(objectId);
        }
    }

    /**
     * Magic Steve: the player answered "no" while paying. One slip used to hide the card for the whole turn (Song of
     * Creation, 2026-12-29); now it is offered once more, and a second "no" hides it so it can't go round for ever.
     */
    public void calledOffManaCast(UUID objectId) {
        if (objectId != null && !calledOffCasts.add(objectId)) {
            failedManaCasts.add(objectId);
        }
    }

    public List<BridgeManaPlanEntry> manaPlan() {
        return manaPlan;
    }

    public void setManaPlan(List<BridgeManaPlanEntry> manaPlan, boolean autoTapFallback) {
        this.manaPlan = manaPlan == null ? null : new ArrayList<>(manaPlan);
        this.manaPlanAutoTapFallback = autoTapFallback;
        this.manaPlanAbilityIndex = null;
        this.manaPlanColor = null;
        this.manaPlanTapPending = false;
    }

    public void clearManaPlan() {
        manaPlan = null;
        manaPlanAbilityIndex = null;
        manaPlanColor = null;
        manaPlanAutoTapFallback = true;
        manaPlanTapPending = false;
    }

    public Integer manaPlanAbilityIndex() {
        return manaPlanAbilityIndex;
    }

    public void setManaPlanAbilityIndex(Integer manaPlanAbilityIndex) {
        this.manaPlanAbilityIndex = manaPlanAbilityIndex;
        this.manaPlanColor = null;
        this.manaPlanTapPending = true;
    }

    public void setManaPlanColor(ManaPaymentSolver.Color color) {
        this.manaPlanColor = color;
    }

    public ManaPaymentSolver.Color manaPlanColor() {
        return manaPlanTapPending ? manaPlanColor : null;
    }

    public boolean manaPlanTapPending() {
        return manaPlanTapPending;
    }

    public Integer consumeManaPlanAbilityIndex() {
        Integer abilityIndex = manaPlanAbilityIndex;
        manaPlanAbilityIndex = null;
        manaPlanColor = null;
        manaPlanTapPending = false;
        return abilityIndex;
    }

    public boolean manaPlanAutoTapFallback() {
        return manaPlanAutoTapFallback;
    }

    public void resetPoolManaTracking() {
        poolManaPayingForId = null;
        poolManaAttempts = 0;
    }

    public int recordPoolManaAttempt(UUID payingForId) {
        if (payingForId != null && payingForId.equals(poolManaPayingForId)) {
            poolManaAttempts++;
        } else {
            poolManaPayingForId = payingForId;
            poolManaAttempts = 1;
        }
        return poolManaAttempts;
    }

    public void resetRuntimeState() {
        failedManaCasts.clear();
        calledOffCasts.clear();
        paymentTries.clear();
        special = null;
        commanderColors.clear();
        endPayment();
        resetPoolManaTracking();
        clearManaPlan();
        lastTurnNumber = -1;
        interactionsThisTurn = 0;
    }
}
