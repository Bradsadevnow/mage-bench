package mage.client.bridge.processor;

import mage.cards.decks.DeckCardInfo;
import mage.cards.decks.DeckCardLists;
import mage.choices.Choice;
import mage.client.bridge.BridgePromptFormatting;
import mage.client.bridge.PendingAction;
import mage.client.bridge.tools.ActionResult;
import mage.client.bridge.tools.ChooseActionTool;
import mage.constants.CardType;
import mage.constants.ManaType;
import mage.interfaces.callback.ClientCallbackMethod;
import mage.players.PlayableObjectStats;
import mage.players.PlayableObjectsList;
import mage.remote.Session;
import mage.util.MultiAmountMessage;
import mage.view.AbilityPickerView;
import mage.view.CardView;
import mage.view.CardsView;
import mage.view.GameClientMessage;
import mage.view.GameView;
import mage.view.ManaPoolView;
import mage.view.PermanentView;
import mage.view.PlayerView;
import org.apache.log4j.Logger;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

public final class BridgeDecisionFlowService {
    private enum DecisionBoundaryStatus {
        READY,
        AUTO_HANDLED,
        CHANGED
    }

    private enum NonDecisionActionStatus {
        NOT_HANDLED,
        AUTO_HANDLED,
        CHANGED
    }

    private record DecisionBoundaryTransition(DecisionBoundaryStatus status, PendingAction action) {
    }

    private static final Pattern REGEX_WHITE = Pattern.compile("\\x7b.{0,2}W.{0,2}\\x7d");
    private static final Pattern REGEX_BLUE = Pattern.compile("\\x7b.{0,2}U.{0,2}\\x7d");
    private static final Pattern REGEX_BLACK = Pattern.compile("\\x7b.{0,2}B.{0,2}\\x7d");
    private static final Pattern REGEX_RED = Pattern.compile("\\x7b.{0,2}R.{0,2}\\x7d");
    private static final Pattern REGEX_GREEN = Pattern.compile("\\x7b.{0,2}G.{0,2}\\x7d");
    private static final Pattern REGEX_COLORLESS = Pattern.compile("\\x7b.{0,2}C.{0,2}\\x7d");
    private static final int MAX_POOL_MANA_ATTEMPTS = 10;

    private final String username;
    private final Logger logger;
    private final BridgeProcessorState processorState;
    private final BridgePublishedQueryState publishedQueryState;
    private final BridgeProcessorServices processorServices;
    private final Supplier<Session> sessionSupplier;
    private final Supplier<Boolean> clientRunningSupplier;
    private final Consumer<String> errorLogger;
    private final BridgeEventLogger eventLogger;
    private final BiConsumer<GameView, String> projectPublishedGameState;

    public BridgeDecisionFlowService(
            String username,
            Logger logger,
            BridgeProcessorState processorState,
            BridgePublishedQueryState publishedQueryState,
            BridgeProcessorServices processorServices,
            Supplier<Session> sessionSupplier,
            Supplier<Boolean> clientRunningSupplier,
            Consumer<String> errorLogger,
            BridgeEventLogger eventLogger,
            BiConsumer<GameView, String> projectPublishedGameState) {
        this.username = username;
        this.logger = logger;
        this.processorState = processorState;
        this.publishedQueryState = publishedQueryState;
        this.processorServices = processorServices;
        this.sessionSupplier = sessionSupplier;
        this.clientRunningSupplier = clientRunningSupplier;
        this.errorLogger = errorLogger;
        this.eventLogger = eventLogger;
        this.projectPublishedGameState = projectPublishedGameState;
    }

    public Map<String, Object> executeDefaultAction() {
        var result = new HashMap<String, Object>();
        PendingAction action = processorState.decisionState().pendingAction();
        if (action == null) {
            result.put("success", false);
            result.put("error", "No pending action");
            attachUnseenChat(result);
            return result;
        }

        processorState.decisionState().clearPendingActionIfCurrent(action);

        UUID gameId = action.gameId();
        ClientCallbackMethod method = action.method();
        Object data = action.data();

        result.put("success", true);
        result.put("action_type", method.name());

        switch (method) {
            case GAME_ASK, GAME_SELECT -> {
                sendBooleanOrDie(gameId, false, "defaultAction:" + method.name());
                result.put("action_taken", "passed_priority");
            }
            case GAME_PLAY_MANA, GAME_PLAY_XMANA -> {
                sendBooleanOrDie(gameId, false, "defaultAction:" + method.name());
                result.put("action_taken", "cancelled_mana");
            }
            case GAME_TARGET -> {
                GameClientMessage targetMsg = (GameClientMessage) data;
                boolean required = targetMsg.isFlag();
                Set<UUID> targets = findValidTargets(targetMsg);
                if (required && targets != null && !targets.isEmpty()) {
                    UUID firstTarget = selectDeterministicTarget(
                        targets,
                        null,
                        targetMsg.getGameView() != null ? targetMsg.getGameView() : processorState.gameState().lastGameView()
                    );
                    sendUuidOrDie(gameId, firstTarget, "defaultAction:GAME_TARGET");
                    result.put("action_taken", "selected_first_target");
                } else {
                    sendBooleanOrDie(gameId, false, "defaultAction:GAME_TARGET_cancel");
                    result.put("action_taken", "cancelled");
                }
            }
            case GAME_CHOOSE_ABILITY -> {
                AbilityPickerView picker = (AbilityPickerView) data;
                Map<UUID, String> abilityChoices = picker.getChoices();
                if (abilityChoices != null && !abilityChoices.isEmpty()) {
                    UUID firstChoice = abilityChoices.keySet().iterator().next();
                    sendUuidOrDie(gameId, firstChoice, "defaultAction:GAME_CHOOSE_ABILITY");
                    result.put("action_taken", "selected_first_ability");
                } else {
                    sendUuidOrDie(gameId, null, "defaultAction:GAME_CHOOSE_ABILITY_null");
                    result.put("action_taken", "no_abilities");
                }
            }
            case GAME_CHOOSE_CHOICE -> {
                GameClientMessage choiceMsg = (GameClientMessage) data;
                Choice choice = choiceMsg.getChoice();
                if (choice != null) {
                    if (choice.isKeyChoice()) {
                        Map<String, String> keyChoices = choice.getKeyChoices();
                        if (keyChoices != null && !keyChoices.isEmpty()) {
                            String firstKey = keyChoices.keySet().iterator().next();
                            sendStringOrDie(gameId, firstKey, "defaultAction:GAME_CHOOSE_CHOICE_key");
                            result.put("action_taken", "selected_first_key_choice");
                        } else {
                            sendStringOrDie(gameId, null, "defaultAction:GAME_CHOOSE_CHOICE_null");
                            result.put("action_taken", "no_choices");
                        }
                    } else {
                        Set<String> choices = choice.getChoices();
                        if (choices != null && !choices.isEmpty()) {
                            String firstChoice = choices.iterator().next();
                            sendStringOrDie(gameId, firstChoice, "defaultAction:GAME_CHOOSE_CHOICE");
                            result.put("action_taken", "selected_first_choice");
                        } else {
                            sendStringOrDie(gameId, null, "defaultAction:GAME_CHOOSE_CHOICE_null");
                            result.put("action_taken", "no_choices");
                        }
                    }
                } else {
                    sendStringOrDie(gameId, null, "defaultAction:GAME_CHOOSE_CHOICE_null");
                    result.put("action_taken", "null_choice");
                }
            }
            case GAME_CHOOSE_PILE -> {
                sendBooleanOrDie(gameId, true, "defaultAction:GAME_CHOOSE_PILE");
                result.put("action_taken", "selected_pile_1");
            }
            case GAME_GET_AMOUNT -> {
                GameClientMessage amountMsg = (GameClientMessage) data;
                int min = amountMsg.getMin();
                sendIntegerOrDie(gameId, min, "defaultAction:GAME_GET_AMOUNT");
                result.put("action_taken", "selected_min_amount");
                result.put("amount", min);
            }
            case GAME_GET_MULTI_AMOUNT -> {
                GameClientMessage multiMsg = (GameClientMessage) data;
                var sb = new StringBuilder();
                if (multiMsg.getMessages() != null) {
                    for (int i = 0; i < multiMsg.getMessages().size(); i++) {
                        if (i > 0) {
                            sb.append(" ");
                        }
                        sb.append(multiMsg.getMessages().get(i).defaultValue);
                    }
                }
                sendStringOrDie(gameId, sb.toString(), "defaultAction:GAME_GET_MULTI_AMOUNT");
                result.put("action_taken", "selected_default_multi_amount");
            }
            default -> {
                result.put("success", false);
                result.put("error", "Unknown action type: " + method);
            }
        }

        attachUnseenChat(result);
        return result;
    }

    public PendingAction currentDecisionAction() {
        while (true) {
            PendingAction action = processorState.decisionState().pendingAction();
            if (action == null) {
                return null;
            }
            DecisionBoundaryTransition transition =
                transitionToDecisionBoundary(action, "currentDecisionAction");
            if (transition.status() == DecisionBoundaryStatus.READY) {
                return transition.action();
            }
        }
    }

    public PendingAction resolvePassPriorityAction(PendingAction action) {
        DecisionBoundaryTransition transition =
            transitionToDecisionBoundary(action, "passPriority");
        return transition.status() == DecisionBoundaryStatus.READY ? transition.action() : null;
    }

    public GameView preparePassPriorityActionView(PendingAction action) {
        if (action.data() instanceof GameClientMessage gcm) {
            GameView gv = gcm.getGameView();
            if (gv != null) {
                updateLastGameView(gv, "passPriority:" + action.method().name());
                processorState.interactionState().advanceTurn(gv);
                return gv;
            }
        }
        return processorState.gameState().lastGameView();
    }

    public boolean requestCannotContinue() {
        return processorState.gameState().superseded()
            || processorState.gameState().playerDead()
            || processorState.gameState().gameOverObserved()
            || !clientRunning();
    }

    public ChooseActionTool.Result noPendingChooseActionResult() {
        var result = new ChooseActionTool.Result();
        return buildChooseActionError(result, "no_pending_action", "No pending action (game over or shutting down)", false, null);
    }

    public BridgeChooseActionStartResult applyChooseAction(
            BridgeChooseActionInput input,
            PendingAction action) {
        var result = new ChooseActionTool.Result();
        result.game_seq = action.gameSeq();
        Integer resolvedIndex = input.index();
        String[] effectiveManaPlan = input.manaPlan();
        String id = input.id();
        Boolean answer = input.answer();
        Integer amount = input.amount();
        int[] amounts = input.amounts();
        Integer pile = input.pile();
        String text = input.text();
        Boolean autoTap = input.autoTap();

        // Magic Steve: a prompt that keeps coming back with nothing changed is answered by the loop guard, once, and
        // recorded as the bridge's act; volume alone never answers for Steve.
        String guarded = guardPrompt(action, loopViewFor(action));
        if (guarded != null) {
            if ("stalled".equals(guarded)) {
                result.success = false;
                result.error = "The bridge's loop guard ran out of recovery: the same prompts keep returning with no progress, so the game is reported stalled.";
                result.error_code = "game_stalled";
                result.retryable = false;
                result.bridge_stalled = true;
            } else {
                result.success = true;
                result.action_taken = "bridge_intervened_loop";
                result.warning = "This prompt kept returning with nothing changed, so the bridge answered it (" + guarded + "); your choice was not sent.";
            }
            attachUnseenChat(result);
            return chooseActionDone(result);
        }

        ClientCallbackMethod method = action.method();
        BridgePublishedActionChoices projectedChoices = refreshProjectedActionChoices("choose_action:apply");
        List<Object> choiceBackings = projectedChoices.backingChoices();

        if (id != null && method != ClientCallbackMethod.GAME_CHOOSE_CHOICE) {
            if (resolvedIndex != null) {
                logger.warn("[" + username + "] choose_action: both id=" + id + " and index=" + resolvedIndex + " provided, preferring id");
                result.warning = "Both id and index provided; used id=" + id + ", ignored index=" + resolvedIndex;
                resolvedIndex = null;
            }
            if ("all".equals(id)) {
                for (int i = 0; i < choiceBackings.size(); i++) {
                    if ("special".equals(choiceBackings.get(i))) {
                        resolvedIndex = i;
                        break;
                    }
                }
                if (resolvedIndex == null) {
                    return chooseActionDone(buildChooseActionError(result, "invalid_choice",
                        "\"all\" is not available in current choices", true, action, true));
                }
            } else {
                UUID resolvedUuid = processorServices.shortIds().tryResolve(id);
                if (resolvedUuid == null) {
                    return chooseActionDone(buildChooseActionError(result, "invalid_choice",
                        "Unknown short ID: " + id + ". Call get_action_choices to see current options.",
                        true, action, true));
                }
                for (int i = 0; i < choiceBackings.size(); i++) {
                    if (resolvedUuid.equals(choiceBackings.get(i))) {
                        resolvedIndex = i;
                        break;
                    }
                }
                if (resolvedIndex == null) {
                    return chooseActionDone(buildChooseActionError(result, "invalid_choice",
                        "Object " + id + " not found in current choices", true, action, true));
                }
            }
        }

        if (effectiveManaPlan != null && effectiveManaPlan.length == 0) {
            effectiveManaPlan = null;
        }

        if (resolvedIndex != null && choiceBackings.isEmpty()) {
            logger.info("[" + username + "] choose_action: auto-populating choices (get_action_choices was not called)");
            projectedChoices = refreshProjectedActionChoices("choose_action:auto_populate");
            choiceBackings = projectedChoices.backingChoices();
        }

        processorState.decisionState().clearPendingActionIfCurrent(action);

        UUID gameId = action.gameId();
        Object data = action.data();
        result.success = true;

        try {
            switch (method) {
                case GAME_ASK -> {
                    if (answer == null) {
                        return chooseActionDone(buildChooseActionError(result, "missing_param",
                            "GAME_ASK requires choice=\"yes\" or choice=\"no\". This is a yes/no question.", true, action));
                    }
                    if (resolvedIndex != null) {
                        logger.warn("[" + username + "] choose_action: ignoring index=" + resolvedIndex + " for GAME_ASK (boolean-only)");
                    }
                    sendBooleanOrDie(gameId, answer, "chooseAction:GAME_ASK");
                    result.action_taken = answer ? "yes" : "no";
                }
                case GAME_SELECT -> {
                    boolean usedIndex = false;
                    if (resolvedIndex != null) {
                        if (resolvedIndex < 0 || resolvedIndex >= choiceBackings.size()) {
                            logChoiceOutOfRangeDiagnostic(method, resolvedIndex, choiceBackings, projectedChoices);
                            if (answer != null) {
                                logger.warn("[" + username + "] choose_action: index " + resolvedIndex
                                    + " out of range, falling through to answer=" + answer + " for GAME_SELECT");
                            } else {
                                return chooseActionDone(buildChooseActionError(result, "index_out_of_range",
                                    "Index " + resolvedIndex + " is out of range"
                                        + " (valid: 0-" + (choiceBackings.size() - 1) + ")"
                                        + ". Call get_action_choices to see current options.", true, action, true));
                            }
                        } else {
                            Object chosen = choiceBackings.get(resolvedIndex);
                            if (chosen instanceof UUID chosenUuid) {
                                if (effectiveManaPlan != null) {
                                    List<BridgeManaPlanEntry> parsedPlan;
                                    try {
                                        parsedPlan = parseManaPlan(effectiveManaPlan);
                                    } catch (IllegalArgumentException e) {
                                        return chooseActionDone(buildChooseActionError(result, "invalid_mana_plan",
                                            "Invalid mana_plan: " + e.getMessage()
                                                + ". Expected: [\"p1\",\"p2:0\",\"RED\"]", true, action));
                                    }
                                    for (BridgeManaPlanEntry entry : parsedPlan) {
                                        if ("tap".equals(entry.type()) && processorServices.shortIds().tryResolve(entry.value()) == null) {
                                            return chooseActionDone(buildChooseActionError(result, "invalid_mana_plan",
                                                "Mana plan references unknown permanent '" + entry.value()
                                                    + "'. Check the board state for correct permanent IDs.", true, action));
                                        }
                                    }
                                    processorState.interactionState().setManaPlan(parsedPlan, !(autoTap != null && !autoTap));
                                    result.mana_plan_set = true;
                                    result.mana_plan_size = parsedPlan.size();
                                } else if (autoTap != null && autoTap) {
                                    processorState.interactionState().clearManaPlan();
                                }
                                sendUuidOrDie(gameId, chosenUuid, "chooseAction:GAME_SELECT_index");
                                result.action_taken = "selected_" + resolvedIndex;
                                usedIndex = true;
                            } else if (chosen instanceof String chosenStr) {
                                sendStringOrDie(gameId, chosenStr, "chooseAction:GAME_SELECT_special");
                                result.action_taken = "special_" + chosenStr;
                                usedIndex = true;
                            } else {
                                return chooseActionDone(buildChooseActionError(result, "internal_error",
                                    "Unexpected choice type at index " + resolvedIndex, false, action));
                            }
                        }
                    }
                    if (!usedIndex) {
                        if (answer != null) {
                            sendBooleanOrDie(gameId, answer, "chooseAction:GAME_SELECT_answer");
                            result.action_taken = answer ? "confirmed" : "passed_priority";
                        } else {
                            return chooseActionDone(buildChooseActionError(result, "missing_param",
                                "GAME_SELECT requires choice=pN to play a card, or choice=\"no\" to pass priority. Call get_action_choices first to see available cards.",
                                true, action, true));
                        }
                    }
                }
                case GAME_PLAY_MANA, GAME_PLAY_XMANA -> {
                    boolean usedManaIndex = false;
                    if (resolvedIndex != null) {
                        if (resolvedIndex < 0 || resolvedIndex >= choiceBackings.size()) {
                            logChoiceOutOfRangeDiagnostic(method, resolvedIndex, choiceBackings, projectedChoices);
                            if (answer != null && !answer) {
                                logger.warn("[" + username + "] choose_action: index " + resolvedIndex
                                    + " out of range, falling through to cancel for GAME_PLAY_MANA");
                            } else {
                                return chooseActionDone(buildChooseActionError(result, "index_out_of_range",
                                    "Index " + resolvedIndex + " is out of range"
                                        + " (valid: 0-" + (choiceBackings.size() - 1) + ")"
                                        + ". Call get_action_choices to see current options.", true, action, true));
                            }
                        } else {
                            Object manaChoice = choiceBackings.get(resolvedIndex);
                            if (manaChoice instanceof UUID manaUuid) {
                                sendUuidOrDie(gameId, manaUuid, "chooseAction:GAME_PLAY_MANA");
                                result.action_taken = "tapped_mana_" + resolvedIndex;
                                usedManaIndex = true;
                            } else if (manaChoice instanceof ManaType manaType) {
                                UUID manaPlayerId = getManaPoolPlayerId(gameId, processorState.gameState().lastGameView());
                                if (manaPlayerId == null) {
                                    return chooseActionDone(buildChooseActionError(result, "internal_error",
                                        "Could not resolve player ID for mana pool selection", false, action));
                                }
                                sendManaTypeOrDie(gameId, manaPlayerId, manaType, "chooseAction:GAME_PLAY_MANA_pool");
                                result.action_taken = "used_pool_" + manaType;
                                usedManaIndex = true;
                            } else {
                                return chooseActionDone(buildChooseActionError(result, "internal_error",
                                    "Unsupported mana choice type at index " + resolvedIndex, false, action));
                            }
                        }
                    }
                    if (!usedManaIndex) {
                        boolean cancel = false;
                        if (answer != null && !answer) {
                            cancel = true;
                        } else if (answer != null && answer && choiceBackings.isEmpty()) {
                            logger.warn("[" + username + "] choose_action: answer=true for GAME_PLAY_MANA with no mana sources, auto-cancelling");
                            cancel = true;
                        }
                        if (cancel) {
                            UUID payingForId = extractPayingForId(action.message());
                            if (payingForId != null) {
                                processorState.interactionState().calledOffManaCast(payingForId);
                            }
                            processorState.interactionState().clearManaPlan();
                            sendBooleanOrDie(gameId, false, "chooseAction:GAME_PLAY_MANA_cancel");
                            result.action_taken = "cancelled_spell";
                        } else {
                            return chooseActionDone(buildChooseActionError(result, "missing_param",
                                "GAME_PLAY_MANA requires choice=pN to choose a mana source, or choice=\"no\" to cancel the spell. Call get_action_choices first to see available mana sources.",
                                true, action, true));
                        }
                    }
                }
                case GAME_TARGET -> {
                    GameClientMessage targetMsg = (GameClientMessage) data;
                    boolean required = targetMsg.isFlag();

                    if (resolvedIndex != null) {
                        if (answer != null) {
                            logger.warn("[" + username + "] choose_action: ignoring answer=" + answer + " because index was also provided for GAME_TARGET");
                        }
                        if (resolvedIndex >= 0 && resolvedIndex < choiceBackings.size()) {
                            UUID targetUUID = (UUID) choiceBackings.get(resolvedIndex);
                            sendUuidOrDie(gameId, targetUUID, "chooseAction:GAME_TARGET_index");
                            result.action_taken = "selected_target_" + resolvedIndex;
                            break;
                        }
                        logChoiceOutOfRangeDiagnostic(method, resolvedIndex, choiceBackings, projectedChoices);
                        if (!required) {
                            return chooseActionDone(buildChooseActionError(result, "index_out_of_range",
                                "Index " + resolvedIndex + " is out of range"
                                    + " (valid: 0-" + (choiceBackings.size() - 1) + ")"
                                    + ". Call get_action_choices to see current targets.", true, action, true));
                        }
                        logger.warn("[" + username + "] choose_action: index " + resolvedIndex
                            + " out of range for required GAME_TARGET (choices="
                            + choiceBackings.size() + "), auto-selecting");
                    } else if (answer != null && !answer) {
                        if (!required) {
                            sendBooleanOrDie(gameId, false, "chooseAction:GAME_TARGET_cancel");
                            result.action_taken = "cancelled";
                            break;
                        }
                        logger.warn("[" + username + "] choose_action: answer=false invalid for required GAME_TARGET, auto-selecting");
                    } else if (!required) {
                        return chooseActionDone(buildChooseActionError(result, "missing_param",
                            "GAME_TARGET requires choice=pN to select a target, or choice=\"no\" to cancel targeting. Call get_action_choices first to see available targets.",
                            true, action, true));
                    }

                    Set<UUID> autoTargets = findValidTargets(targetMsg);
                    if (autoTargets != null && !autoTargets.isEmpty()) {
                        UUID firstTarget = selectDeterministicTarget(
                            autoTargets,
                            choiceBackings,
                            targetMsg.getGameView() != null ? targetMsg.getGameView() : processorState.gameState().lastGameView()
                        );
                        logger.warn("[" + username + "] choose_action: auto-selecting first target for required GAME_TARGET");
                        sendUuidOrDie(gameId, firstTarget, "chooseAction:GAME_TARGET_auto_select");
                        result.action_taken = "auto_selected_required_target";
                        result.warning = "Required target auto-selected. Use get_action_choices first, then index=N.";
                    } else {
                        logger.error("[" + username + "] Required GAME_TARGET has no valid targets — cancelling to avoid infinite loop");
                        sendBooleanOrDie(gameId, false, "chooseAction:GAME_TARGET_no_valid");
                        result.action_taken = "cancelled_no_valid_targets";
                    }
                }
                case GAME_CHOOSE_ABILITY -> {
                    if (resolvedIndex == null && answer != null && !answer) {
                        sendUuidOrDie(gameId, null, "chooseAction:GAME_CHOOSE_ABILITY_cancel");
                        result.action_taken = "cancelled";
                        break;
                    }
                    if (resolvedIndex == null) {
                        return chooseActionDone(buildChooseActionError(result, "missing_param",
                            "GAME_CHOOSE_ABILITY requires index=N. Call get_action_choices first to see the available abilities, then choose_action with the index of the one you want.",
                            true, action, true));
                    }
                    if (resolvedIndex < 0 || resolvedIndex >= choiceBackings.size()) {
                        logChoiceOutOfRangeDiagnostic(method, resolvedIndex, choiceBackings, projectedChoices);
                        return chooseActionDone(buildChooseActionError(result, "index_out_of_range",
                            "Index " + resolvedIndex + " is out of range"
                                + " (valid: 0-" + (choiceBackings.size() - 1) + ")"
                                + ". Call get_action_choices to see current options.", true, action, true));
                    }
                    UUID abilityUUID = (UUID) choiceBackings.get(resolvedIndex);
                    sendUuidOrDie(gameId, abilityUUID, "chooseAction:GAME_CHOOSE_ABILITY");
                    result.action_taken = "selected_ability_" + resolvedIndex;
                }
                case GAME_CHOOSE_CHOICE -> {
                    if (text != null && !text.isEmpty()) {
                        GameClientMessage choiceMsg = (GameClientMessage) data;
                        Choice choiceObj = choiceMsg.getChoice();
                        if (choiceObj == null) {
                            return chooseActionDone(buildChooseActionError(result, "internal_error", "No choice available", false, action));
                        }
                        if (choiceObj.isKeyChoice()) {
                            Map<String, String> keyChoices = choiceObj.getKeyChoices();
                            String matchedKey = null;
                            if (keyChoices != null) {
                                for (Map.Entry<String, String> entry : keyChoices.entrySet()) {
                                    if (entry.getValue().equalsIgnoreCase(text) || entry.getKey().equalsIgnoreCase(text)) {
                                        matchedKey = entry.getKey();
                                        break;
                                    }
                                }
                            }
                            if (matchedKey == null) {
                                return chooseActionDone(buildChooseActionError(result, "invalid_choice",
                                    "'" + text + "' is not a valid choice", true, action, true));
                            }
                            sendStringOrDie(gameId, matchedKey, "chooseAction:GAME_CHOOSE_CHOICE_key");
                        } else {
                            Set<String> choices = choiceObj.getChoices();
                            String matched = null;
                            if (choices != null) {
                                for (String choice : choices) {
                                    if (choice.equalsIgnoreCase(text)) {
                                        matched = choice;
                                        break;
                                    }
                                }
                            }
                            if (matched == null) {
                                return chooseActionDone(buildChooseActionError(result, "invalid_choice",
                                    "'" + text + "' is not a valid choice", true, action, true));
                            }
                            sendStringOrDie(gameId, matched, "chooseAction:GAME_CHOOSE_CHOICE");
                        }
                        result.action_taken = "selected_choice_text_" + text;
                        break;
                    }
                    if (id != null && !id.isEmpty()) {
                        return chooseActionDone(buildChooseActionError(result, "invalid_choice",
                            "GAME_CHOOSE_CHOICE does not accept choice=\"" + id + "\" by name. Use text=\"" + id + "\" or choice=N with the current options.",
                            true, action, true));
                    }
                    if (resolvedIndex == null) {
                        return chooseActionDone(buildChooseActionError(result, "missing_param",
                            "Integer 'index' or string 'text' required for GAME_CHOOSE_CHOICE", true, action, true));
                    }
                    if (resolvedIndex < 0 || resolvedIndex >= choiceBackings.size()) {
                        logChoiceOutOfRangeDiagnostic(method, resolvedIndex, choiceBackings, projectedChoices);
                        return chooseActionDone(buildChooseActionError(result, "index_out_of_range",
                            "Index " + resolvedIndex + " is out of range"
                                + " (valid: 0-" + (choiceBackings.size() - 1) + ")"
                                + ". Call get_action_choices to see current options.", true, action, true));
                    }
                    String choiceStr = (String) choiceBackings.get(resolvedIndex);
                    sendStringOrDie(gameId, choiceStr, "chooseAction:GAME_CHOOSE_CHOICE_index");
                    result.action_taken = "selected_choice_" + resolvedIndex;
                }
                case GAME_CHOOSE_PILE -> {
                    if (pile == null) {
                        return chooseActionDone(buildChooseActionError(result, "missing_param",
                            "Integer 'pile' (1 or 2) required for GAME_CHOOSE_PILE", true, action));
                    }
                    boolean pileChoice = pile == 1;
                    sendBooleanOrDie(gameId, pileChoice, "chooseAction:GAME_CHOOSE_PILE");
                    result.action_taken = "selected_pile_" + pile;
                }
                case GAME_GET_AMOUNT -> {
                    if (amount == null) {
                        return chooseActionDone(buildChooseActionError(result, "missing_param",
                            "Integer 'amount' required for GAME_GET_AMOUNT", true, action));
                    }
                    GameClientMessage msg = (GameClientMessage) data;
                    int clamped = Math.max(msg.getMin(), Math.min(msg.getMax(), amount));
                    sendIntegerOrDie(gameId, clamped, "chooseAction:GAME_GET_AMOUNT");
                    result.action_taken = "amount_" + clamped;
                }
                case GAME_GET_MULTI_AMOUNT -> {
                    if (amounts == null) {
                        return chooseActionDone(buildChooseActionError(result, "missing_param",
                            "Array 'amounts' required for GAME_GET_MULTI_AMOUNT", true, action));
                    }
                    GameClientMessage msg = (GameClientMessage) data;
                    String validationError = validateMultiAmountInput(msg, amounts);
                    if (validationError != null) {
                        return chooseActionDone(buildChooseActionError(result, "invalid_multi_amount", validationError, true, action));
                    }
                    var sb = new StringBuilder();
                    for (int i = 0; i < amounts.length; i++) {
                        if (i > 0) {
                            sb.append(" ");
                        }
                        sb.append(amounts[i]);
                    }
                    sendStringOrDie(gameId, sb.toString(), "chooseAction:GAME_GET_MULTI_AMOUNT");
                    result.action_taken = "multi_amount";
                }
                default -> {
                    return chooseActionDone(buildChooseActionError(result, "unknown_action_type", "Unknown action type: " + method, false, null));
                }
            }
        } catch (BridgeResponseDeliveryException e) {
            result.success = false;
            result.error = e.getMessage();
            result.error_code = "response_delivery_failed";
            result.retryable = false;
            attachUnseenChat(result);
            return chooseActionDone(result);
        } finally {
            if (Boolean.FALSE.equals(result.success)) {
                logger.warn("[" + username + "] choose_action failed: " + result.error);
            }
        }

        return chooseActionAwaitNextDecision(result);
    }

    public ChooseActionTool.Result chooseActionDeliveryErrorResult(String message) {
        var result = new ChooseActionTool.Result();
        result.success = false;
        result.error = message;
        result.error_code = "response_delivery_failed";
        result.retryable = false;
        attachUnseenChat(result);
        return result;
    }

    public boolean clearPendingActionIfCurrent(PendingAction action) {
        return processorState.decisionState().clearPendingActionIfCurrent(action);
    }

    public String detectCombatSelect(PendingAction action) {
        if (action == null || action.method() != ClientCallbackMethod.GAME_SELECT) {
            return null;
        }
        Object data = action.data();
        if (data instanceof GameClientMessage gameClientMessage) {
            Map<String, Serializable> options = gameClientMessage.getOptions();
            if (options != null) {
                if (options.containsKey("possibleAttackers")) {
                    return "attackers";
                }
                if (options.containsKey("possibleBlockers")) {
                    return "blockers";
                }
            }
        }
        return null;
    }

    public UUID resolveShortId(String shortId) {
        return processorServices.shortIds().resolve(shortId);
    }

    public Set<UUID> validTargets(PendingAction action) {
        if (!(action.data() instanceof GameClientMessage targetMsg)) {
            return null;
        }
        return findValidTargets(targetMsg);
    }

    public ChooseActionTool.Result buildChooseActionError(
            ChooseActionTool.Result result,
            String errorCode,
            String message,
            boolean retryable,
            PendingAction action) {
        return buildChooseActionError(result, errorCode, message, retryable, action, false);
    }

    public void finishChooseActionWithNextDecision(
            ChooseActionTool.Result result,
            PendingAction previousAction,
            PendingAction nextAction) {
        result.game_seq = nextAction.gameSeq();
        mergeActionChoices(result, null, nextAction);
        String summary = "after=" + summarizePendingAction(previousAction)
            + ",woke_to=" + summarizePendingAction(nextAction)
            + ",gameOver=" + processorState.gameState().gameOverObserved();
        logger.info("[" + username + "] chooseAction wakeup: " + summary);
        eventLogger.log("CHOOSE_ACTION_WAKEUP", nextAction.gameId(), summary);
        attachBridgeOutbox(result);
    }

    public void finishChooseActionWithoutNextDecision(
            ChooseActionTool.Result result,
            PendingAction previousAction) {
        String summary = "after=" + summarizePendingAction(previousAction)
            + ",woke_to=game_over"
            + ",playerDead=" + processorState.gameState().playerDead()
            + ",activeGame=" + processorState.gameState().hasActiveGame()
            + ",clientRunning=" + clientRunning();
        logger.info("[" + username + "] chooseAction wakeup: " + summary);
        eventLogger.log("CHOOSE_ACTION_WAKEUP", previousAction.gameId(), summary);
        attachUnseenChat(result);
    }

    public void finishBatchChooseActionWithNextDecision(
            ChooseActionTool.Result result,
            PendingAction nextAction) {
        result.game_seq = nextAction.gameSeq();
        mergeActionChoices(result, null, nextAction);
        attachBridgeOutbox(result);
    }

    public void finishBatchChooseActionWithoutNextDecision(ChooseActionTool.Result result) {
        attachUnseenChat(result);
    }

    public ChooseActionTool.Result cancelledChooseActionResult(
            PendingAction previousAction,
            ChooseActionTool.Result partialResult) {
        ChooseActionTool.Result result = partialResult != null ? partialResult : new ChooseActionTool.Result();
        result.success = false;
        result.error = "Cancelled while waiting for choose_action";
        result.error_code = "cancelled";
        result.retryable = false;
        attachUnseenChat(result);
        if (previousAction != null) {
            String summary = "after=" + summarizePendingAction(previousAction) + ",woke_to=cancelled";
            logger.info("[" + username + "] chooseAction wakeup: " + summary);
            eventLogger.log("CHOOSE_ACTION_WAKEUP", previousAction.gameId(), summary);
        }
        return result;
    }

    public ActionResult pendingActionResult(
            PendingAction action,
            String stopReason,
            Long boardCursorParam) {
        return pendingActionResult(action, stopReason, boardCursorParam, null);
    }

    public ActionResult pendingActionResult(
            PendingAction action,
            String stopReason,
            Long boardCursorParam,
            Consumer<ActionResult> customizer) {
        var result = new ActionResult();
        result.action_pending = true;
        result.action_type = action.method().name();
        result.game_seq = action.gameSeq();
        result.stop_reason = stopReason;
        if (customizer != null) {
            customizer.accept(result);
        }
        attachUnseenChat(result);
        mergeActionChoices(result, boardCursorParam, action);
        return result;
    }

    public ActionResult stackResolvedResult(PendingAction action, Long boardCursorParam) {
        return pendingActionResult(action, "stack_resolved", boardCursorParam);
    }

    public ActionResult stepYieldResult(PendingAction action, GameView gameView, String stopReason, Long boardCursorParam) {
        return pendingActionResult(action, stopReason, boardCursorParam, result -> {
            if (gameView != null && gameView.getStep() != null) {
                result.current_step = gameView.getStep().toString();
            }
        });
    }

    public UUID lowestStackObjectId(GameView gameView) {
        if (gameView == null || gameView.getStack() == null || gameView.getStack().isEmpty()) {
            return null;
        }
        UUID lowest = null;
        for (UUID stackObjectId : gameView.getStack().keySet()) {
            lowest = stackObjectId;
        }
        return lowest;
    }

    public boolean stackContains(GameView gameView, UUID stackObjectId) {
        return gameView != null
            && gameView.getStack() != null
            && stackObjectId != null
            && gameView.getStack().containsKey(stackObjectId);
    }

    public void finalizePassPriorityResult(
            BridgePassPriorityFlow flow,
            String until,
            int actionsPassed,
            PendingAction action,
            GameView view,
            ActionResult result,
            boolean actionPending) {
        processorState.decisionState().clearPendingPassPriorityFlowIfCurrent(flow);
        attachUnseenChat(result);
        logPassPriorityReturn(until, actionsPassed, action, view, result, actionPending);
    }

    public void attachUnseenChat(Map<String, Object> result) {
        processorState.gameLogState().attachUnseenChat(
            result,
            processorState.gameState().playerDead(),
            processorState.gameState().gameOverObserved()
        );
        BridgeLoopGuard guard = loopGuard();
        if (processorState.gameState().gameOverObserved()) {
            guard.gameOver();
        }
        List<Map<String, Object>> interventions = guard.drainInterventions();
        if (interventions != null) {
            result.put("bridge_interventions", interventions);
        }
        List<Map<String, Object>> diagnostics = guard.drainDiagnostics();
        if (diagnostics != null) {
            result.put("bridge_diagnostics", diagnostics);
        }
        if (guard.stalled()) {
            result.put("bridge_stalled", true);
        }
    }

    public void attachUnseenChat(ActionResult result) {
        processorState.gameLogState().attachUnseenChat(
            result,
            processorState.gameState().playerDead(),
            processorState.gameState().gameOverObserved()
        );
        attachBridgeOutbox(result);
    }

    /**
     * What the bridge answered for the player since the last result. Every result carries it, including the
     * choose_action wakeups that never attach chat: a player answering prompt after prompt never calls
     * pass_priority, and in the first live game (2026-12-20_01-21-54) two mana cancels waited there unseen.
     */
    public void attachBridgeOutbox(ActionResult result) {
        BridgeLoopGuard guard = loopGuard();
        if (processorState.gameState().gameOverObserved()) {
            guard.gameOver();
        }
        List<Map<String, Object>> interventions = guard.drainInterventions();
        if (interventions != null) {
            if (result.bridge_interventions != null) {
                interventions.addAll(0, result.bridge_interventions);
            }
            result.bridge_interventions = interventions;
        }
        List<Map<String, Object>> diagnostics = guard.drainDiagnostics();
        if (diagnostics != null) {
            if (result.bridge_diagnostics != null) {
                diagnostics.addAll(0, result.bridge_diagnostics);
            }
            result.bridge_diagnostics = diagnostics;
        }
        if (guard.stalled()) {
            result.bridge_stalled = true;
        }
    }

    // ---- Magic Steve loop guard adapter -------------------------------------------------------------------------

    /** The guard, wired once to the bridge log so every record and outcome is on disk even if no result follows. */
    public BridgeLoopGuard loopGuard() {
        BridgeLoopGuard guard = processorState.interactionState().loopGuard();
        if (!loopGuardWired) {
            loopGuardWired = true;
            guard.setListener(rec -> {
                String json = new com.google.gson.Gson().toJson(rec);
                logger.warn("[" + username + "] Bridge intervention: " + json);
                eventLogger.log("BRIDGE_INTERVENTION", processorState.gameState().currentGameId(), json);
            });
        }
        return guard;
    }

    private boolean loopGuardWired = false;

    public GameView loopViewFor(PendingAction action) {
        if (action != null && action.data() instanceof GameClientMessage gcm && gcm.getGameView() != null) {
            return gcm.getGameView();
        }
        return processorState.gameState().lastGameView();
    }

    /** The guard's view of a prompt: what is asked, what can be chosen, and the state answering it could change. */
    public BridgeLoopGuard.Observation loopObservation(PendingAction action, GameView view) {
        BridgeLoopFingerprint fp = new BridgeLoopFingerprint();
        String method = action == null ? "" : action.method().name();
        String message = action == null ? "" : action.message();
        fp.prompt(method, message);
        java.util.Collection<Object> choiceIds = new ArrayList<>();
        if (action != null && action.data() instanceof GameClientMessage gcm) {
            fp.limits(gcm.getMin() + "-" + gcm.getMax() + (gcm.isFlag() ? "|required" : ""));
            if (action.method() == ClientCallbackMethod.GAME_TARGET) {
                Set<UUID> targets = findValidTargets(gcm);
                if (targets != null) {
                    choiceIds.addAll(targets);
                }
            } else if (gcm.getTargets() != null) {
                choiceIds.addAll(gcm.getTargets());
            }
            Choice choice = gcm.getChoice();
            if (choice != null) {
                if (choice.isKeyChoice() && choice.getKeyChoices() != null) {
                    choiceIds.addAll(choice.getKeyChoices().keySet());
                } else if (choice.getChoices() != null) {
                    choiceIds.addAll(choice.getChoices());
                }
            }
        } else if (action != null && action.data() instanceof AbilityPickerView picker && picker.getChoices() != null) {
            choiceIds.addAll(picker.getChoices().keySet());
        }
        if (view != null && action != null && action.method() == ClientCallbackMethod.GAME_SELECT
                && view.getCanPlayObjects() != null && view.getCanPlayObjects().getObjects() != null) {
            choiceIds.addAll(view.getCanPlayObjects().getObjects().keySet());
        }
        fp.choices(choiceIds);
        int turn = -1;
        String step = "";
        if (view != null) {
            turn = view.getTurn();
            step = String.valueOf(view.getStep());
            fp.where(turn, step, view.getActivePlayerName(), view.getPriorityPlayerName());
            fp.stack(view.getStack() == null ? null : view.getStack().keySet());
            StringBuilder combat = new StringBuilder();
            if (view.getCombat() != null) {
                for (mage.view.CombatGroupView group : view.getCombat()) {
                    combat.append(group.getAttackers() == null ? "" : group.getAttackers().keySet())
                        .append("->").append(group.getDefenderId())
                        .append('/').append(group.getBlockers() == null ? "" : group.getBlockers().keySet()).append(';');
                }
            }
            fp.combat(combat.toString());
            if (view.getPlayers() != null) {
                for (PlayerView player : view.getPlayers()) {
                    ManaPoolView pool = player.getManaPool();
                    String poolText = pool == null ? "" : pool.getWhite() + "," + pool.getBlue() + "," + pool.getBlack()
                        + "," + pool.getRed() + "," + pool.getGreen() + "," + pool.getColorless();
                    StringBuilder counters = new StringBuilder();
                    if (player.getCounters() != null) {
                        for (mage.view.CounterView counter : player.getCounters()) {
                            counters.append(counter.getName()).append(':').append(counter.getCount()).append(',');
                        }
                    }
                    fp.player(player.getName(), player.getLife(), poolText, player.getHandCount(), player.getLibraryCount(),
                        player.getGraveyard() == null ? 0 : player.getGraveyard().size(),
                        player.getExile() == null ? 0 : player.getExile().size(), counters.toString());
                    if (player.getBattlefield() != null) {
                        for (PermanentView permanent : player.getBattlefield().values()) {
                            List<String> permanentCounters = new ArrayList<>();
                            if (permanent.getCounters() != null) {
                                for (mage.view.CounterView counter : permanent.getCounters()) {
                                    permanentCounters.add(counter.getName() + ":" + counter.getCount());
                                }
                            }
                            fp.permanent(permanent.getId(), permanent.isTapped(), permanent.getDamage(), permanentCounters,
                                permanent.getAttachments(), permanent.getAttachedTo());
                        }
                    }
                }
            }
        }
        int seq = action == null ? -1 : action.gameSeq();
        return new BridgeLoopGuard.Observation(seq, turn, step, method, message, fp.hash(), fp.summary());
    }

    /**
     * Shows a prompt to the guard before it is answered. Returns null to go on as usual, "stalled" when the guard has
     * given up, or a description of what the bridge sent when it answered this one prompt itself.
     */
    public String guardPrompt(PendingAction action, GameView view) {
        if (action == null) {
            return null;
        }
        BridgeLoopGuard guard = loopGuard();
        BridgeLoopGuard.Observation observation = loopObservation(action, view);
        BridgeLoopGuard.Verdict verdict = guard.observe(observation);
        if (verdict.kind == BridgeLoopGuard.Kind.NONE) {
            return null;
        }
        if (verdict.kind == BridgeLoopGuard.Kind.STALLED) {
            if (processorState.decisionState().pendingAction() == action) {
                guard.recordStall(observation, verdict.evidence);
            }
            logger.warn("[" + username + "] Loop guard: recovery exhausted, reporting the game stalled at " + action.method().name());
            return "stalled";
        }
        String response = safeLoopResponse(action, view);
        logger.warn("[" + username + "] Loop guard (" + verdict.reason + "): " + response + " at " + action.method().name()
            + " \"" + abbreviateForLog(action.message(), 80) + "\"");
        guard.recordIntervention(observation, verdict.reason, response, verdict.evidence);
        executeDefaultAction();
        return response;
    }

    /** What the default answer to this prompt is, said plainly (the table in docs/MAGIC.md). */
    private String safeLoopResponse(PendingAction action, GameView view) {
        String message = action.message() == null ? "" : action.message().toLowerCase(java.util.Locale.ROOT);
        switch (action.method()) {
            case GAME_SELECT:
                if (message.contains("attacker")) {
                    return "declared no attackers";
                }
                if (message.contains("blocker")) {
                    return "declared no blockers";
                }
                return "passed priority";
            case GAME_ASK:
                return "answered no";
            case GAME_PLAY_MANA:
            case GAME_PLAY_XMANA:
                return "cancelled the payment";
            case GAME_TARGET: {
                GameClientMessage msg = (GameClientMessage) action.data();
                Set<UUID> targets = findValidTargets(msg);
                if (msg.isFlag() && targets != null && !targets.isEmpty()) {
                    UUID first = selectDeterministicTarget(targets, null, view);
                    return "mandatory target: chose the bridge's first legal target " + first;
                }
                return "declined the optional target";
            }
            case GAME_CHOOSE_ABILITY:
                return "mandatory choice: picked the first ability offered";
            default:
                return "mandatory choice: the bridge's default answer for " + action.method().name();
        }
    }

    /** A record of something the bridge answered outside the guard (a forced cancel), with what is known. */
    private void recordBridgeAnswer(PendingAction action, String reasonCode, String response) {
        recordBridgeAnswer(action, null, reasonCode, response);
    }

    private void recordBridgeAnswer(PendingAction action, GameClientMessage mana, String reasonCode, String response) {
        GameView view = action != null ? loopViewFor(action)
            : mana != null && mana.getGameView() != null ? mana.getGameView() : processorState.gameState().lastGameView();
        BridgeLoopGuard.Observation observation;
        if (action != null) {
            observation = loopObservation(action, view);
        } else {
            String prompt = mana == null || mana.getMessage() == null ? "" : mana.getMessage();
            observation = new BridgeLoopGuard.Observation(-1, view == null ? -1 : view.getTurn(),
                view == null ? "" : String.valueOf(view.getStep()), "GAME_PLAY_MANA", prompt, "", "mana payment");
        }
        loopGuard().recordIntervention(observation, reasonCode, response, Map.of());
    }

    public String username() {
        return username;
    }

    public int interactionsThisTurn() {
        return processorState.interactionState().interactionsThisTurn();
    }

    public int maxInteractionsPerTurn() {
        return processorState.interactionState().maxInteractionsPerTurn();
    }

    public int lastTurnNumber() {
        return processorState.interactionState().lastTurnNumber();
    }

    public UUID currentGameId() {
        return processorState.gameState().currentGameId();
    }

    public GameView lastGameView() {
        return processorState.gameState().lastGameView();
    }

    public boolean hasActiveGame() {
        return processorState.gameState().hasActiveGame();
    }

    public boolean superseded() {
        return processorState.gameState().superseded();
    }

    public boolean playerDead() {
        return processorState.gameState().playerDead();
    }

    public boolean gameEverStarted() {
        return processorState.gameState().gameEverStarted();
    }

    public boolean clientRunning() {
        return clientRunningSupplier.get();
    }

    public long lastActionableCallbackAt() {
        return processorState.gameState().lastActionableCallbackAt();
    }

    public long lastCallbackReceivedAt() {
        return processorState.gameState().lastCallbackReceivedAt();
    }

    public void declareZombieGame(long absoluteIdleMs) {
        logger.error("[" + username + "] Zombie game detected: no actionable callback for "
            + absoluteIdleMs + "ms, declaring game dead");
        errorLogger.accept("Zombie game detected: no actionable callback for " + absoluteIdleMs + "ms");
        processorState.gameState().markPlayerDead();
    }

    public boolean failedManaCast(UUID objectId) {
        return processorState.interactionState().failedManaCast(objectId);
    }

    public static String validateMultiAmountInput(GameClientMessage msg, int[] amounts) {
        List<MultiAmountMessage> items = msg.getMessages();
        if (items == null) {
            throw new IllegalStateException("GAME_GET_MULTI_AMOUNT is missing item metadata");
        }

        int expectedCount = items.size();
        String expectedEntries = expectedCount + " " + (expectedCount == 1 ? "entry" : "entries");
        String expectedShape = "Expected " + expectedCount + " amount"
            + (expectedCount == 1 ? "" : "s")
            + " and total " + formatAmountRange(msg.getMin(), msg.getMax()) + ".";

        if (amounts.length != expectedCount) {
            return "Invalid 'amounts' for GAME_GET_MULTI_AMOUNT: expected " + expectedEntries
                + ", got " + amounts.length + ". " + expectedShape;
        }

        long total = 0;
        for (int i = 0; i < expectedCount; i++) {
            MultiAmountMessage item = items.get(i);
            int value = amounts[i];
            total += value;
            if (value < item.min || value > item.max) {
                return "Invalid 'amounts' for GAME_GET_MULTI_AMOUNT: amounts[" + i + "]=" + value
                    + " is outside item range " + formatAmountRange(item.min, item.max)
                    + ". " + expectedShape;
            }
        }

        if (total < msg.getMin() || total > msg.getMax()) {
            return "Invalid 'amounts' for GAME_GET_MULTI_AMOUNT: total " + total
                + " is outside allowed range " + formatAmountRange(msg.getMin(), msg.getMax())
                + ". " + expectedShape;
        }

        return null;
    }

    private ChooseActionTool.Result buildChooseActionError(
            ChooseActionTool.Result result,
            String errorCode,
            String message,
            boolean retryable,
            PendingAction action,
            boolean attachChoices) {
        result.success = false;
        result.error = message;
        result.error_code = errorCode;
        result.retryable = retryable;
        processorState.decisionState().restorePendingAction(action);
        if (attachChoices) {
            attachChoicesToError(result);
        }
        attachUnseenChat(result);
        return result;
    }

    private void attachChoicesToError(ChooseActionTool.Result errorResult) {
        BridgePublishedActionChoices projectedChoices = refreshProjectedActionChoices("attach_choices_to_error");
        ActionResult choicesResult = projectedChoices.copyForRead(null);
        if (choicesResult.choices != null) {
            errorResult.choices = choicesResult.choices;
        }
    }

    private BridgePublishedActionChoices refreshProjectedActionChoices(String cause) {
        publishedQueryState.projectActionChoices(cause);
        return publishedQueryState.currentProjectedActionChoices();
    }

    private void mergeActionChoices(ActionResult result, Long boardCursorParam, PendingAction action) {
        publishedQueryState.projectActionChoices("merge_action_choices");
        ActionResult choices = publishedQueryState.currentActionChoicesForRead(boardCursorParam);
        if (!Boolean.TRUE.equals(choices.action_pending)
                || !action.method().name().equals(choices.action_type)
                || choices.game_seq != action.gameSeq()) {
            result.warning = "Action changed before choices were fetched";
            return;
        }
        result.mergeFrom(choices);
    }

    private DecisionBoundaryTransition transitionToDecisionBoundary(PendingAction action, String source) {
        if (action == null) {
            return new DecisionBoundaryTransition(DecisionBoundaryStatus.CHANGED, null);
        }
        NonDecisionActionStatus nonDecisionStatus = maybeAutoHandleNonDecisionAction(action, source);
        if (nonDecisionStatus == NonDecisionActionStatus.AUTO_HANDLED) {
            return new DecisionBoundaryTransition(DecisionBoundaryStatus.AUTO_HANDLED, null);
        }
        if (nonDecisionStatus == NonDecisionActionStatus.CHANGED) {
            return new DecisionBoundaryTransition(DecisionBoundaryStatus.CHANGED, null);
        }
        if (processorState.decisionState().pendingAction() != action) {
            return new DecisionBoundaryTransition(DecisionBoundaryStatus.CHANGED, null);
        }
        return new DecisionBoundaryTransition(DecisionBoundaryStatus.READY, action);
    }

    private NonDecisionActionStatus maybeAutoHandleNonDecisionAction(PendingAction action, String source) {
        NonDecisionActionStatus special = maybeAnswerSpecialPayment(action, source);
        if (special != NonDecisionActionStatus.NOT_HANDLED) {
            return special;
        }
        if (action.method() == ClientCallbackMethod.GAME_PLAY_MANA
                || action.method() == ClientCallbackMethod.GAME_PLAY_XMANA) {
            return maybeAutoHandlePendingManaAction(action, source);
        }
        if (action.method() == ClientCallbackMethod.GAME_CHOOSE_CHOICE) {
            return maybeAnswerManaColor(action, source);
        }
        if (action.method() != ClientCallbackMethod.GAME_CHOOSE_ABILITY) {
            processorState.interactionState().endPayment();
        }
        if (action.method() != ClientCallbackMethod.GAME_TARGET
                && action.method() != ClientCallbackMethod.GAME_CHOOSE_ABILITY) {
            return NonDecisionActionStatus.NOT_HANDLED;
        }
        if (action.method() == ClientCallbackMethod.GAME_TARGET) {
            return maybeAutoHandleGameTarget(action, source);
        }
        return maybeAutoHandleGameChooseAbility(action, source);
    }

    private NonDecisionActionStatus maybeAutoHandleGameTarget(PendingAction action, String source) {
        GameClientMessage targetMsg = (GameClientMessage) action.data();
        Set<UUID> targets = findValidTargets(targetMsg);
        boolean required = targetMsg.isFlag();

        if (!required && (targets == null || targets.isEmpty())) {
            if (clearPendingActionIfCurrent(action)) {
                logger.info("[" + username + "] " + source
                    + ": auto-cancelling optional GAME_TARGET with no valid targets");
                recordBridgeAnswer(action, "optional_target_no_legal_target", "declined the optional target (it had no legal target)");
                sendBooleanOrDie(action.gameId(), false, "auto-cancel optional GAME_TARGET");
                return NonDecisionActionStatus.AUTO_HANDLED;
            }
            return processorState.decisionState().pendingAction() != action
                ? NonDecisionActionStatus.CHANGED
                : NonDecisionActionStatus.NOT_HANDLED;
        }

        UUID onlyTarget = selectSingleRequiredTarget(targetMsg);
        if (onlyTarget == null) {
            return NonDecisionActionStatus.NOT_HANDLED;
        }

        if (clearPendingActionIfCurrent(action)) {
            logger.info("[" + username + "] " + source
                + ": auto-selecting single required GAME_TARGET " + onlyTarget.toString().substring(0, 8));
            GameView gameView = targetMsg.getGameView();
            updateLastGameView(gameView, source + ":single_required_target");
            sendUuidOrDie(action.gameId(), onlyTarget, "auto-select single required GAME_TARGET");
            return NonDecisionActionStatus.AUTO_HANDLED;
        }
        return processorState.decisionState().pendingAction() != action
            ? NonDecisionActionStatus.CHANGED
            : NonDecisionActionStatus.NOT_HANDLED;
    }

    private NonDecisionActionStatus maybeAutoHandlePendingManaAction(PendingAction action, String source) {
        if (!clearPendingActionIfCurrent(action)) {
            return processorState.decisionState().pendingAction() != action
                ? NonDecisionActionStatus.CHANGED
                : NonDecisionActionStatus.NOT_HANDLED;
        }

        try {
            boolean handled = handleGamePlayManaAuto(action.gameId(), (GameClientMessage) action.data());
            if (handled) {
                logger.info("[" + username + "] " + source
                    + ": auto-resolved pending " + action.method().name() + " at decision boundary");
                return NonDecisionActionStatus.AUTO_HANDLED;
            }
        } catch (BridgeResponseDeliveryException e) {
            throw e;
        } catch (Exception e) {
            errorLogger.accept("Pending mana auto-handler exception: " + e.getMessage());
            logger.debug("[" + username + "] Pending mana auto-handler stack trace", e);
        }

        processorState.decisionState().restorePendingActionIfEmpty(action);
        return processorState.decisionState().pendingAction() != action
            ? NonDecisionActionStatus.CHANGED
            : NonDecisionActionStatus.NOT_HANDLED;
    }

    /**
     * Magic Steve: a mana plan answers only the question its own tap raises, "which of this source's mana abilities".
     * A plan is kept after it pays, and it used to answer every ability question with the first option: Spymaster's
     * Vault tapped for mana instead of conniving, and Shambling Ghast's mode was never asked (2026-12-27, game 2).
     */
    private boolean manaPlanAnswers(Map<UUID, String> choices) {
        BridgeInteractionState state = processorState.interactionState();
        if (state.manaPlan() == null) {
            return false;
        }
        return choices.size() == 1
            || state.manaPlanTapPending() && choices.values().stream()
                .anyMatch(text -> text != null && ADDS_MANA.matcher(BridgePromptFormatting.stripHtml(text)).find());
    }

    /** Whether this mana ability makes one mana of the color, by itself or by choosing it. */
    private boolean makesOnly(String text, ManaPaymentSolver.Color color) {
        ManaPaymentSolver.Ability ability = ManaPaymentSolver.read(BridgePromptFormatting.stripHtml(String.valueOf(text)),
            myLandTypes(processorState.gameState().lastGameView()));
        return ability != null && ability.feed() == null
            && (ability.made().equals(List.of(color)) || ability.count() == 1 && ability.any().contains(color));
    }

    private static final Pattern ADDS_MANA = Pattern.compile("\\badds?\\b", Pattern.CASE_INSENSITIVE);

    private NonDecisionActionStatus maybeAutoHandleGameChooseAbility(PendingAction action, String source) {
        AbilityPickerView picker = (AbilityPickerView) action.data();
        Map<UUID, String> choices = picker.getChoices();

        if (choices == null || choices.isEmpty()) {
            if (clearPendingActionIfCurrent(action)) {
                logger.warn("[" + username + "] " + source
                    + ": auto-selecting ability: no choices, sending null");
                sendUuidOrDie(action.gameId(), null, "auto GAME_CHOOSE_ABILITY null_choice");
                return NonDecisionActionStatus.AUTO_HANDLED;
            }
            return processorState.decisionState().pendingAction() != action
                ? NonDecisionActionStatus.CHANGED
                : NonDecisionActionStatus.NOT_HANDLED;
        }

        // Magic Steve: he already picked the card, and it has one thing to do.
        if (choices.size() == 1 && processorState.interactionState().manaPlan() == null
                && String.valueOf(picker.getMessage()).startsWith("Choose spell or ability to play")) {
            if (!clearPendingActionIfCurrent(action)) {
                return NonDecisionActionStatus.CHANGED;
            }
            sendUuidOrDie(action.gameId(), choices.keySet().iterator().next(), "auto GAME_CHOOSE_ABILITY only_one");
            return NonDecisionActionStatus.AUTO_HANDLED;
        }

        ManaPaymentSolver.Color planned = processorState.interactionState().manaPlanColor();
        if (planned != null && choices.size() > 1) {
            List<UUID> made = choices.entrySet().stream().filter(entry -> makesOnly(entry.getValue(), planned)).map(Map.Entry::getKey).toList();
            if (made.size() != 1) {
                return NonDecisionActionStatus.NOT_HANDLED;   // two ways to make it, or none: ask
            }
            if (!clearPendingActionIfCurrent(action)) {
                return NonDecisionActionStatus.CHANGED;
            }
            processorState.interactionState().consumeManaPlanAbilityIndex();
            sendUuidOrDie(action.gameId(), made.getFirst(), "auto GAME_CHOOSE_ABILITY plan_color");
            return NonDecisionActionStatus.AUTO_HANDLED;
        }

        if (manaPlanAnswers(choices)) {
            if (clearPendingActionIfCurrent(action)) {
                Integer abilityIdx = processorState.interactionState().consumeManaPlanAbilityIndex();
                UUID selected;
                if (abilityIdx != null) {
                    List<UUID> abilityIds = new ArrayList<>(choices.keySet());
                    if (abilityIdx >= 0 && abilityIdx < abilityIds.size()) {
                        selected = abilityIds.get(abilityIdx);
                        logger.info("[" + username + "] " + source
                            + ": mana plan selecting ability " + abilityIdx + ": \""
                            + picker.getMessage() + "\" -> " + choices.get(selected));
                    } else {
                        logger.warn("[" + username + "] " + source
                            + ": mana plan ability index " + abilityIdx
                            + " out of range (0-" + (abilityIds.size() - 1) + ") for \""
                            + picker.getMessage() + "\", cancelling spell");
                        processorState.interactionState().clearManaPlan();
                        processorState.gameLogState().addSystemMessage("[System] Spell cancelled — mana plan ability index was incorrect.");
                        eventLogger.log("SPELL_CANCELLED", processorState.gameState().currentGameId(), "mana plan ability index out of range");
                        sendUuidOrDie(action.gameId(), null, "auto GAME_CHOOSE_ABILITY bad_mana_plan");
                        return NonDecisionActionStatus.AUTO_HANDLED;
                    }
                } else {
                    selected = choices.keySet().iterator().next();
                    if (choices.size() == 1) {
                        logger.info("[" + username + "] " + source
                            + ": mana plan auto-selecting sole ability: \""
                            + picker.getMessage() + "\" -> " + choices.get(selected));
                    } else {
                        logger.info("[" + username + "] " + source
                            + ": mana plan no ability index, picking first of "
                            + choices.size() + ": \"" + picker.getMessage()
                            + "\" -> " + choices.get(selected));
                    }
                }
                sendUuidOrDie(action.gameId(), selected, "auto GAME_CHOOSE_ABILITY mana_plan");
                return NonDecisionActionStatus.AUTO_HANDLED;
            }
            return processorState.decisionState().pendingAction() != action
                ? NonDecisionActionStatus.CHANGED
                : NonDecisionActionStatus.NOT_HANDLED;
        }

        return maybeAnswerManaAbility(action, picker, source);
    }

    /**
     * Magic Steve: after "special", XMage asks which special payment, then what to give for it one at a time, and for
     * convoke sometimes a color. Answered from the plan payFromPlan made; any other prompt means it is over.
     */
    private NonDecisionActionStatus maybeAnswerSpecialPayment(PendingAction action, String source) {
        BridgeInteractionState state = processorState.interactionState();
        BridgeInteractionState.Special special = state.special();
        if (special == null) {
            return NonDecisionActionStatus.NOT_HANDLED;
        }
        String keyword = special.kind().keyword;
        String prompt = String.valueOf(action.message()).toLowerCase(java.util.Locale.ROOT);
        if (action.method() == ClientCallbackMethod.GAME_CHOOSE_ABILITY) {
            Map<UUID, String> choices = ((AbilityPickerView) action.data()).getChoices();
            UUID selected = choices == null ? null : choices.entrySet().stream()
                .filter(entry -> entry.getValue() != null && entry.getValue().toLowerCase(java.util.Locale.ROOT).contains(keyword))
                .map(Map.Entry::getKey).findFirst().orElse(null);
            if (!clearPendingActionIfCurrent(action)) {
                return NonDecisionActionStatus.CHANGED;
            }
            if (selected == null) {
                logger.warn("[" + username + "] " + source + ": " + keyword + " wasn't offered: " + choices);
                state.setSpecial(null);
            }
            sendUuidOrDie(action.gameId(), selected, "auto GAME_CHOOSE_ABILITY " + keyword);
            return NonDecisionActionStatus.AUTO_HANDLED;
        }
        if (action.method() == ClientCallbackMethod.GAME_TARGET && prompt.contains(special.kind().prompt)) {
            Set<UUID> targets = findValidTargets((GameClientMessage) action.data());
            if (!clearPendingActionIfCurrent(action)) {
                return NonDecisionActionStatus.CHANGED;
            }
            while (!special.left().isEmpty()) {
                UUID given = special.left().remove(0);
                if (targets != null && targets.contains(given)) {
                    logger.info("[" + username + "] " + source + ": " + keyword + " uses " + given.toString().substring(0, 8));
                    sendUuidOrDie(action.gameId(), given, "auto GAME_TARGET " + keyword);
                    return NonDecisionActionStatus.AUTO_HANDLED;
                }
            }
            state.setSpecial(null);
            sendBooleanOrDie(action.gameId(), false, "auto GAME_TARGET " + keyword + " done");
            return NonDecisionActionStatus.AUTO_HANDLED;
        }
        if (action.method() == ClientCallbackMethod.GAME_CHOOSE_CHOICE && prompt.contains("mana color to reduce")
                && action.data() instanceof GameClientMessage message && message.getChoice() != null) {
            String answer = message.getChoice().getChoices().stream()
                .filter(name -> ManaPaymentSolver.color(name) == special.color()).findFirst().orElse(null);
            if (answer != null) {
                if (!clearPendingActionIfCurrent(action)) {
                    return NonDecisionActionStatus.CHANGED;
                }
                sendStringOrDie(action.gameId(), answer, "auto GAME_CHOOSE_CHOICE " + keyword);
                return NonDecisionActionStatus.AUTO_HANDLED;
            }
        }
        state.setSpecial(null);
        return NonDecisionActionStatus.NOT_HANDLED;
    }

    /** What he could give for this kind of payment: untapped artifacts or creatures, or the cards in his graveyard. */
    private static List<AlternatePayment.Helper> helpers(AlternatePayment.Kind kind, PlayerView me, CardView spell) {
        var helpers = new ArrayList<AlternatePayment.Helper>();
        if (kind == AlternatePayment.Kind.DELVE) {
            boolean countsSpells = spell.getRules().stream().anyMatch(r -> r != null && r.contains("instant and sorcery card exiled with it"));
            for (Map.Entry<UUID, CardView> entry : me.getGraveyard().entrySet()) {
                CardView card = entry.getValue();
                boolean instant = card.getCardTypes().contains(CardType.INSTANT) || card.getCardTypes().contains(CardType.SORCERY);
                int order = countsSpells && instant ? 0 : card.getCardTypes().contains(CardType.CREATURE) ? 3 : card.isLand() ? 1 : 2;
                helpers.add(new AlternatePayment.Helper(entry.getKey().toString(), AlternatePayment.usableFromGraveyard(card.getRules()), order));
            }
            return helpers;
        }
        for (Map.Entry<UUID, PermanentView> entry : me.getBattlefield().entrySet()) {
            PermanentView permanent = entry.getValue();
            if (permanent.isTapped() || !permanent.getCardTypes().contains(kind == AlternatePayment.Kind.CONVOKE ? CardType.CREATURE : CardType.ARTIFACT)) {
                continue;
            }
            if (kind == AlternatePayment.Kind.IMPROVISE) {
                boolean taps = permanent.getRules() != null && permanent.getRules().stream().anyMatch(r -> r != null && r.contains("{T}"));
                helpers.add(new AlternatePayment.Helper(entry.getKey().toString(), permanent.isCreature(), taps ? 1 : 0));
                continue;
            }
            int power;
            try {
                power = Integer.parseInt(permanent.getPower());
            } catch (NumberFormatException e) {
                power = 0;
            }
            var colors = new java.util.HashSet<ManaPaymentSolver.Color>();
            mage.ObjectColor color = permanent.getColor();
            if (color != null) {
                if (color.isWhite()) colors.add(ManaPaymentSolver.Color.W);
                if (color.isBlue()) colors.add(ManaPaymentSolver.Color.U);
                if (color.isBlack()) colors.add(ManaPaymentSolver.Color.B);
                if (color.isRed()) colors.add(ManaPaymentSolver.Color.R);
                if (color.isGreen()) colors.add(ManaPaymentSolver.Color.G);
            }
            helpers.add(new AlternatePayment.Helper(entry.getKey().toString(), false, power, colors));
        }
        return helpers;
    }

    /** Magic Steve: XMage asks which of a land's mana abilities to use for the tap the payment solver just made. */
    private NonDecisionActionStatus maybeAnswerManaAbility(PendingAction action, AbilityPickerView picker, String source) {
        ManaPaymentSolver.Step step = processorState.interactionState().paymentStep();
        if (step == null || step.ability() == null) {
            return NonDecisionActionStatus.NOT_HANDLED;
        }
        Set<ManaPaymentSolver.Color> landTypes = myLandTypes(processorState.gameState().lastGameView());
        GameView view = processorState.gameState().lastGameView();
        PermanentView tapped = view == null || view.getMyPlayer() == null || step.sourceId() == null ? null
            : view.getMyPlayer().getBattlefield().get(UUID.fromString(step.sourceId()));
        UUID selected = null;
        for (Map.Entry<UUID, String> choice : picker.getChoices().entrySet()) {
            String text = BridgePromptFormatting.stripHtml(choice.getValue());
            if (tapped != null) {
                text = CommanderColors.named(ManaPaymentSolver.whole(text, tapped.getRules(), tapped.getName()),
                    processorState.interactionState().commanderColors().of(view.getMyPlayer().getPlayerId()));
            }
            ManaPaymentSolver.Ability offered = ManaPaymentSolver.read(text, landTypes);
            if (offered == null) {
                // Eldrazi Temple's {C}{C} or Castle Garenbrig's six {G} was planned only if it can be spent here; anything else unreadable isn't the plan.
                offered = ManaPaymentSolver.read(SPEND_ONLY.matcher(text).replaceFirst("."), landTypes);
            }
            if (selected == null && step.ability().sameAs(offered)) {
                selected = choice.getKey();
            }
        }
        if (selected == null) {
            return NonDecisionActionStatus.NOT_HANDLED;
        }
        if (!clearPendingActionIfCurrent(action)) {
            return NonDecisionActionStatus.CHANGED;
        }
        logger.info("[" + username + "] " + source + ": payment uses " + step.ability().text());
        sendUuidOrDie(action.gameId(), selected, "auto GAME_CHOOSE_ABILITY payment");
        return NonDecisionActionStatus.AUTO_HANDLED;
    }

    private static final Pattern SPEND_ONLY = Pattern.compile("\\.\\s+Spend this mana.*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern MANA_QUESTION = Pattern.compile("color of mana to add|pick a mana type", Pattern.CASE_INSENSITIVE);

    /** Magic Steve: "Select a color of mana" in the middle of a payment, answered when what is owed decides it. */
    private NonDecisionActionStatus maybeAnswerManaColor(PendingAction action, String source) {
        String owed = processorState.interactionState().owedCost();
        ManaPaymentSolver.Color planned = processorState.interactionState().manaPlanColor();
        Choice choice = action.data() instanceof GameClientMessage message ? message.getChoice() : null;
        if (owed == null && planned == null || choice == null || !MANA_QUESTION.matcher(String.valueOf(action.message())).find()) {
            return NonDecisionActionStatus.NOT_HANDLED;
        }
        var answers = new java.util.LinkedHashMap<ManaPaymentSolver.Color, String>();
        int offered = 0;
        if (choice.isKeyChoice()) {
            for (Map.Entry<String, String> entry : choice.getKeyChoices().entrySet()) {
                offered++;
                answers.put(ManaPaymentSolver.color(entry.getValue()), entry.getKey());
            }
        } else {
            for (String name : choice.getChoices()) {
                offered++;
                answers.put(ManaPaymentSolver.color(name), name);
            }
        }
        if (answers.isEmpty() || answers.containsKey(null) || answers.size() != offered) {
            return NonDecisionActionStatus.NOT_HANDLED;   // some other question
        }
        // The color his mana plan named for this source comes first.
        ManaPaymentSolver.Color color = planned != null && answers.containsKey(planned) ? planned
            : owed == null ? null : ManaPaymentSolver.colorFor(
                processorState.interactionState().paymentStep(), owed, answers.keySet());
        if (color == null) {
            return NonDecisionActionStatus.NOT_HANDLED;
        }
        if (!clearPendingActionIfCurrent(action)) {
            return NonDecisionActionStatus.CHANGED;
        }
        if (planned != null) {
            processorState.interactionState().consumeManaPlanAbilityIndex();
        }
        logger.info("[" + username + "] " + source + ": payment of " + owed + " makes " + color);
        sendStringOrDie(action.gameId(), answers.get(color), "auto GAME_CHOOSE_CHOICE payment");
        return NonDecisionActionStatus.AUTO_HANDLED;
    }

    private static Set<ManaPaymentSolver.Color> myLandTypes(GameView gameView) {
        var rules = new ArrayList<String>();
        PlayerView me = gameView == null ? null : gameView.getMyPlayer();
        if (me != null) {
            for (PermanentView permanent : me.getBattlefield().values()) {
                if (permanent.isLand() && permanent.getRules() != null) {
                    rules.addAll(permanent.getRules());
                }
            }
        }
        return ManaPaymentSolver.landTypes(rules);
    }

    /**
     * Magic Steve: take the next tap of a payment that covers everything still owed. False when there is no such plan or
     * something can't be read; the older land-by-land payment then runs as before.
     */
    private boolean payFromPlan(UUID gameId, GameView gameView, String messageText, UUID payingForId) {
        BridgeInteractionState state = processorState.interactionState();
        ManaPaymentSolver.Step before = state.paymentStep();
        String owed = ManaPaymentSolver.owed(messageText);
        state.startPaymentStep(owed, null);
        PlayerView me = gameView == null ? null : gameView.getMyPlayer();
        PlayableObjectsList playable = gameView == null ? null : gameView.getCanPlayObjects();
        if (owed == null || me == null || playable == null) {
            return false;
        }
        ManaPaymentSolver.Step step;
        Set<ManaPaymentSolver.Color> counted = null;
        if (before != null && before.feeder() != null && payingForId != null && payingForId.toString().equals(before.feeds())) {
            step = before.nextFeeder();   // the land's own cost: the lands set aside for it
        } else {
            CardView spell = payingForId == null ? null : processorServices.viewLocator().findCardViewById(payingForId, gameView);
            if (spell == null) {
                // The prompt carries the card's id; on the stack the spell has its own, so it is found by name.
                String shown = BridgePromptFormatting.stripHtml(messageText);
                spell = gameView.getStack().values().stream().filter(card -> ManaPaymentSolver.isFor(shown, card.getName())).findFirst().orElse(null);
            }
            boolean counts = spell != null && ManaPaymentSolver.countsColors(spell.getRules())
                && AlternatePayment.of(spell.getRules()) == null
                && ManaPaymentSolver.isFor(BridgePromptFormatting.stripHtml(messageText), spell.getName());
            if (spell != null && !counts && ManaPaymentSolver.caresAboutColors(spell.getRules())) {
                state.endPayment();   // which colors to spend is the pilot's choice
                return false;
            }
            counted = counts ? state.countedColors(payingForId) : null;
            // By name too: the prompt for an Adventure names the Adventure, which isn't a creature spell.
            boolean creature = spell != null && spell.isCreature()
                && ManaPaymentSolver.isFor(BridgePromptFormatting.stripHtml(messageText), spell.getName());
            boolean eldrazi = spell != null && spell.getColor() != null && spell.getColor().isColorless()
                && spell.getSubTypes().contains(mage.constants.SubType.ELDRAZI);
            Set<ManaPaymentSolver.Color> identity = state.commanderColors().of(me.getPlayerId());
            var sources = new ArrayList<ManaPaymentSolver.Source>();
            for (Map.Entry<UUID, PlayableObjectStats> entry : playable.getObjects().entrySet()) {
                List<String> abilities = entry.getValue().getAllManaAbilityNames().stream().map(BridgePromptFormatting::stripHtml).toList();
                if (entry.getKey().equals(payingForId) || abilities.isEmpty()) {
                    continue;
                }
                PermanentView permanent = me.getBattlefield().get(entry.getKey());
                if (permanent == null) {
                    logger.info("[" + username + "] Payment: no plan, mana from outside the battlefield: " + abilities);
                    return false;
                }
                sources.add(new ManaPaymentSolver.Source(entry.getKey().toString(), abilities.stream()
                    .map(text -> ManaPaymentSolver.whole(text, permanent.getRules(), permanent.getName()))
                    .map(text -> CommanderColors.named(text, identity))
                    .map(text -> eldrazi ? ManaPaymentSolver.eldraziMana(text) : text)
                    .map(text -> creature ? ManaPaymentSolver.creatureMana(text) : text).toList(), permanent.isCreature()));
            }
            var pool = new ArrayList<ManaPaymentSolver.Color>();
            ManaPoolView floating = getMyManaPoolView(gameView);
            for (ManaPaymentSolver.Color color : ManaPaymentSolver.Color.values()) {
                for (int i = 0; i < getManaPoolCount(floating, poolType(color)); i++) {
                    pool.add(color);
                }
            }
            AlternatePayment.Kind kind = spell == null ? null : AlternatePayment.of(spell.getRules());
            AlternatePayment.Plan plan = kind == null ? null
                : AlternatePayment.next(kind, owed, sources, helpers(kind, me, spell), pool, myLandTypes(gameView));
            if (plan != null && plan.step() == null) {
                if (!gameView.getSpecial() || !state.tryPayment(payingForId + " " + owed + " " + kind)) {
                    return false;
                }
                logger.info("[" + username + "] Payment: \"" + messageText + "\" -> " + kind.keyword + " with " + plan.give().size());
                state.resetPoolManaTracking();
                state.setSpecial(new BridgeInteractionState.Special(kind,
                    new ArrayList<>(plan.give().stream().map(UUID::fromString).toList()), plan.color()));
                sendStringOrDie(gameId, "special", "manaAuto:" + kind.keyword);
                return true;
            }
            if (plan != null) {
                step = plan.step();
            } else {
                Set<ManaPaymentSolver.Color> spent = counted == null ? null : new java.util.HashSet<>(counted);
                if (spent != null) {
                    pool.forEach(spent::remove);   // made by an earlier tap, but still floating: spending it adds its color
                }
                List<ManaPaymentSolver.Step> steps = ManaPaymentSolver.plan(owed, sources, pool, myLandTypes(gameView), spent);
                step = steps == null ? null : steps.get(0);
            }
            if (step == null) {
                logger.info("[" + username + "] Payment: no plan for " + owed + " from " + sources + ", floating " + pool);
            }
        }
        if (step == null || !state.tryPayment(payingForId + " " + owed + " " + step.sourceId() + " " + step.color())) {
            return false;
        }
        if (step.sourceId() == null) {
            UUID manaPlayerId = getManaPoolPlayerId(gameId, gameView);
            if (manaPlayerId == null) {
                return false;
            }
            logger.info("[" + username + "] Payment: \"" + messageText + "\" -> floating " + step.color());
            state.startPaymentStep(owed, step);
            if (counted != null) {
                counted.add(step.color());
            }
            sendManaTypeOrDie(gameId, manaPlayerId, poolType(step.color()), "manaAuto:payment_pool");
            return true;
        }
        UUID sourceId = UUID.fromString(step.sourceId());
        PlayableObjectStats stats = playable.getObjects().get(sourceId);
        if (stats == null || stats.getAllManaAbilityNames().isEmpty()) {
            return false;
        }
        state.startPaymentStep(owed, step);
        if (counted != null) {
            counted.addAll(step.color() == null ? step.ability().made() : List.of(step.color()));
        }
        state.resetPoolManaTracking();
        logger.info("[" + username + "] Payment: \"" + messageText + "\" -> tapping " + step.sourceId().substring(0, 8)
            + " for " + (step.color() == null ? step.ability().made() : step.color()));
        sendUuidOrDie(gameId, sourceId, "manaAuto:payment_tap");
        return true;
    }

    private static ManaType poolType(ManaPaymentSolver.Color color) {
        return switch (color) {
            case W -> ManaType.WHITE;
            case U -> ManaType.BLUE;
            case B -> ManaType.BLACK;
            case R -> ManaType.RED;
            case G -> ManaType.GREEN;
            case C -> ManaType.COLORLESS;
        };
    }

    private void logChoiceOutOfRangeDiagnostic(
            ClientCallbackMethod method,
            Integer index,
            List<Object> choices,
            BridgePublishedActionChoices projectedChoices) {
        long generatedAtMs = projectedChoices.generatedAtMs();
        long ageMs = generatedAtMs == 0 ? -1 : System.currentTimeMillis() - generatedAtMs;
        PendingAction nowPending = processorState.decisionState().pendingAction();
        String nowPendingType = nowPending == null ? "none" : nowPending.method().name();
        logger.warn("[" + username + "] choose_action out-of-range diagnostic: "
            + "method=" + method.name()
            + ", index=" + index
            + ", choices_size=" + choices.size()
            + ", pending_now=" + nowPendingType
            + ", last_choices_action=" + (projectedChoices.actionType() == null ? "none" : projectedChoices.actionType())
            + ", last_choices_response="
            + (projectedChoices.responseType() == null ? "none" : projectedChoices.responseType())
            + ", last_choices_count=" + projectedChoices.choiceCount()
            + ", last_choices_age_ms=" + ageMs);
    }

    private void logPassPriorityReturn(
            String until,
            int actionsPassed,
            PendingAction action,
            GameView gameView,
            ActionResult result,
            boolean returnedChoices) {
        String actionMethod = action != null ? action.method().name() : "none";
        String actionGameId = action != null ? String.valueOf(action.gameId()) : "null";
        int callbackGameSeq = action != null ? action.gameSeq() : -1;
        String step = gameViewStep(gameView);
        String summary = "until=" + until
            + ",stop_reason=" + result.stop_reason
            + ",actionsPassed=" + actionsPassed
            + ",callbackMethod=" + actionMethod
            + ",callbackGameId=" + actionGameId
            + ",callbackGameSeq=" + callbackGameSeq
            + ",step=" + step
            + ",autoPassedBeforeReturn=" + (actionsPassed > 0)
            + ",returnedChoices=" + returnedChoices
            + ",pendingAction=" + summarizePendingAction(processorState.decisionState().pendingAction());
        logger.info("[" + username + "] passPriority RETURN: " + summary);
        eventLogger.log(
            "PASS_PRIORITY_RETURN",
            action != null ? action.gameId() : processorState.gameState().currentGameId(),
            summary
        );
    }

    private String summarizePendingAction(PendingAction action) {
        if (action == null) {
            return "none";
        }
        return "method=" + action.method().name()
            + ",gameId=" + action.gameId()
            + ",gameSeq=" + action.gameSeq()
            + ",message=" + abbreviateForLog(action.message(), 120);
    }

    private static String abbreviateForLog(String value, int maxChars) {
        if (value == null) {
            return "null";
        }
        String normalized = value.replace('\n', ' ').replace('\r', ' ');
        if (normalized.length() <= maxChars) {
            return normalized;
        }
        return normalized.substring(0, Math.max(0, maxChars - 3)) + "...";
    }

    private String gameViewStep(GameView gameView) {
        if (gameView == null || gameView.getStep() == null) {
            return "null";
        }
        return gameView.getStep().toString();
    }

    private static String formatAmountRange(int min, int max) {
        if (min == max) {
            return Integer.toString(min);
        }
        return min + "-" + max;
    }

    private static BridgeChooseActionStartResult chooseActionDone(ChooseActionTool.Result result) {
        return new BridgeChooseActionStartResult(result, false);
    }

    private static BridgeChooseActionStartResult chooseActionAwaitNextDecision(ChooseActionTool.Result result) {
        return new BridgeChooseActionStartResult(result, true);
    }

    private void updateLastGameView(GameView gameView, String source) {
        boolean updated = processorState.gameState().updateLastGameView(gameView, source, logger, username);
        if (updated) {
            processorState.interactionState().advanceTurn(gameView);
            projectPublishedGameState.accept(gameView, source);
        }
    }

    private void sendIntegerOrDie(UUID gameId, int data, String context) {
        boolean ok = sessionSupplier.get().sendPlayerInteger(gameId, data);
        if (!ok) {
            declareResponseFailed("sendPlayerInteger(" + data + ")", context, gameId);
        }
    }

    public void sendBooleanOrDie(UUID gameId, boolean data, String context) {
        boolean ok = sessionSupplier.get().sendPlayerBoolean(gameId, data);
        if (!ok) {
            declareResponseFailed("sendPlayerBoolean(" + data + ")", context, gameId);
        }
    }

    public void sendUuidOrDie(UUID gameId, UUID data, String context) {
        boolean ok = sessionSupplier.get().sendPlayerUUID(gameId, data);
        if (!ok) {
            declareResponseFailed("sendPlayerUUID(" + data + ")", context, gameId);
        }
    }

    public void sendStringOrDie(UUID gameId, String data, String context) {
        boolean ok = sessionSupplier.get().sendPlayerString(gameId, data);
        if (!ok) {
            declareResponseFailed("sendPlayerString(" + data + ")", context, gameId);
        }
    }

    private void sendManaTypeOrDie(UUID gameId, UUID playerId, ManaType data, String context) {
        boolean ok = sessionSupplier.get().sendPlayerManaType(gameId, playerId, data);
        if (!ok) {
            declareResponseFailed("sendPlayerManaType(" + data + ")", context, gameId);
        }
    }

    private void declareResponseFailed(String call, String context, UUID gameId) {
        String msg = call + " failed — server did not receive response"
            + " (context=" + context + ", gameId=" + gameId + ")";
        logger.error("[" + username + "] CRITICAL: " + msg);
        errorLogger.accept(msg);
        processorState.gameState().markPlayerDead();
        throw new BridgeResponseDeliveryException(msg);
    }

    private Set<UUID> findValidTargets(GameClientMessage message) {
        Set<UUID> targets = message.getTargets();
        if (targets != null && !targets.isEmpty()) {
            return targets;
        }

        Map<String, Serializable> options = message.getOptions();
        if (options != null) {
            Object possibleTargets = options.get("possibleTargets");
            if (possibleTargets instanceof Set<?> possibleSet) {
                @SuppressWarnings("unchecked")
                Set<UUID> possible = (Set<UUID>) possibleSet;
                if (!possible.isEmpty()) {
                    return possible;
                }
            }
        }

        CardsView cardsView = message.getCardsView1();
        if (cardsView != null && !cardsView.isEmpty()) {
            return cardsView.keySet();
        }
        return null;
    }

    private UUID selectSingleRequiredTarget(GameClientMessage message) {
        if (message == null || !message.isFlag()) {
            return null;
        }
        Set<UUID> targets = findValidTargets(message);
        if (targets == null || targets.size() != 1) {
            return null;
        }
        return selectDeterministicTarget(
            targets,
            null,
            message.getGameView() != null ? message.getGameView() : processorState.gameState().lastGameView()
        );
    }

    private UUID selectDeterministicTarget(Set<UUID> targets, List<Object> choices, GameView gameView) {
        if (targets == null || targets.isEmpty()) {
            return null;
        }
        if (choices != null && !choices.isEmpty()) {
            for (Object choice : choices) {
                if (choice instanceof UUID candidate && targets.contains(candidate)) {
                    return candidate;
                }
            }
        }
        UUID selected = null;
        int selectedSeq = Integer.MAX_VALUE;
        for (UUID candidate : targets) {
            int seq = processorServices.viewLocator().getStableShortIdSequence(
                candidate,
                processorServices.viewLocator().findCardViewById(candidate, gameView),
                gameView
            );
            if (selected == null || seq < selectedSeq) {
                selected = candidate;
                selectedSeq = seq;
            }
        }
        return selected;
    }

    private UUID extractPayingForId(String message) {
        if (message == null) {
            return null;
        }
        int idx = message.indexOf("object_id='");
        if (idx < 0) {
            return null;
        }
        int start = idx + "object_id='".length();
        int end = message.indexOf("'", start);
        if (end <= start) {
            return null;
        }
        try {
            return UUID.fromString(message.substring(start, end));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private ManaPoolView getMyManaPoolView(GameView gameView) {
        if (gameView == null) {
            return null;
        }
        PlayerView myPlayer = gameView.getMyPlayer();
        if (myPlayer == null) {
            return null;
        }
        return myPlayer.getManaPool();
    }

    private int getManaPoolCount(ManaPoolView manaPool, ManaType manaType) {
        if (manaPool == null) {
            return 0;
        }
        return switch (manaType) {
            case WHITE -> manaPool.getWhite();
            case BLUE -> manaPool.getBlue();
            case BLACK -> manaPool.getBlack();
            case RED -> manaPool.getRed();
            case GREEN -> manaPool.getGreen();
            case COLORLESS -> manaPool.getColorless();
            case GENERIC -> 0;
        };
    }

    private void addPreferredPoolManaChoice(List<ManaType> orderedChoices, ManaPoolView manaPool, ManaType manaType) {
        if (getManaPoolCount(manaPool, manaType) > 0 && !orderedChoices.contains(manaType)) {
            orderedChoices.add(manaType);
        }
    }

    private boolean hasExplicitManaSymbol(String promptText) {
        if (promptText == null) {
            return false;
        }
        return REGEX_WHITE.matcher(promptText).find()
            || REGEX_BLUE.matcher(promptText).find()
            || REGEX_BLACK.matcher(promptText).find()
            || REGEX_RED.matcher(promptText).find()
            || REGEX_GREEN.matcher(promptText).find()
            || REGEX_COLORLESS.matcher(promptText).find();
    }

    private boolean addExplicitPoolChoices(List<ManaType> orderedChoices, ManaPoolView manaPool, String promptText) {
        if (promptText == null) {
            return false;
        }
        boolean hasExplicitSymbols = false;
        if (REGEX_WHITE.matcher(promptText).find()) {
            hasExplicitSymbols = true;
            addPreferredPoolManaChoice(orderedChoices, manaPool, ManaType.WHITE);
        }
        if (REGEX_BLUE.matcher(promptText).find()) {
            hasExplicitSymbols = true;
            addPreferredPoolManaChoice(orderedChoices, manaPool, ManaType.BLUE);
        }
        if (REGEX_BLACK.matcher(promptText).find()) {
            hasExplicitSymbols = true;
            addPreferredPoolManaChoice(orderedChoices, manaPool, ManaType.BLACK);
        }
        if (REGEX_RED.matcher(promptText).find()) {
            hasExplicitSymbols = true;
            addPreferredPoolManaChoice(orderedChoices, manaPool, ManaType.RED);
        }
        if (REGEX_GREEN.matcher(promptText).find()) {
            hasExplicitSymbols = true;
            addPreferredPoolManaChoice(orderedChoices, manaPool, ManaType.GREEN);
        }
        if (REGEX_COLORLESS.matcher(promptText).find()) {
            hasExplicitSymbols = true;
            addPreferredPoolManaChoice(orderedChoices, manaPool, ManaType.COLORLESS);
        }
        return hasExplicitSymbols;
    }

    private List<ManaType> getPoolManaChoices(GameView gameView, String promptText) {
        ManaPoolView manaPool = getMyManaPoolView(gameView);
        if (manaPool == null) {
            return new ArrayList<>();
        }
        var orderedChoices = new ArrayList<ManaType>();
        boolean hasExplicitSymbols = addExplicitPoolChoices(orderedChoices, manaPool, promptText);
        if (hasExplicitSymbols) {
            return orderedChoices;
        }
        addPreferredPoolManaChoice(orderedChoices, manaPool, ManaType.WHITE);
        addPreferredPoolManaChoice(orderedChoices, manaPool, ManaType.BLUE);
        addPreferredPoolManaChoice(orderedChoices, manaPool, ManaType.BLACK);
        addPreferredPoolManaChoice(orderedChoices, manaPool, ManaType.RED);
        addPreferredPoolManaChoice(orderedChoices, manaPool, ManaType.GREEN);
        addPreferredPoolManaChoice(orderedChoices, manaPool, ManaType.COLORLESS);
        return orderedChoices;
    }

    private List<BridgeManaPlanEntry> parseManaPlan(String[] arr) {
        var plan = new ArrayList<BridgeManaPlanEntry>();
        for (String entry : arr) {
            if (isPoolColor(entry)) {
                plan.add(new BridgeManaPlanEntry("pool", entry));
            } else {
                int colonIdx = entry.indexOf(':');
                if (colonIdx >= 0) {
                    String shortId = entry.substring(0, colonIdx);
                    String which = entry.substring(colonIdx + 1);
                    ManaPaymentSolver.Color color = ManaPaymentSolver.color(which);
                    plan.add(color != null ? new BridgeManaPlanEntry("tap", shortId, null, color)
                        : new BridgeManaPlanEntry("tap", shortId, Integer.parseInt(which)));
                } else {
                    plan.add(new BridgeManaPlanEntry("tap", entry));
                }
            }
        }
        return plan;
    }

    private static boolean isPoolColor(String value) {
        try {
            ManaType.valueOf(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private boolean cancelSpellFromBadManaPlan(UUID gameId, UUID payingForId) {
        processorState.interactionState().markFailedManaCast(payingForId);
        processorState.interactionState().clearManaPlan();
        processorState.gameLogState().addSystemMessage("[System] Spell cancelled — mana plan was incorrect or incomplete.");
        eventLogger.log("SPELL_CANCELLED", processorState.gameState().currentGameId(), "mana plan was incorrect or incomplete");
        recordBridgeAnswer(null, "mana_plan_unusable", "cancelled the spell: the mana plan was incorrect or incomplete");
        sendBooleanOrDie(gameId, false, "cancelSpellFromBadManaPlan");
        return true;
    }

    private UUID getManaPoolPlayerId(UUID gameId, GameView gameView) {
        if (gameView != null) {
            PlayerView myPlayer = gameView.getMyPlayer();
            if (myPlayer != null && myPlayer.getPlayerId() != null) {
                return myPlayer.getPlayerId();
            }
        }
        return processorState.gameState().playerIdForGame(gameId);
    }

    /**
     * A tap cost that also taps a creature needs a second untapped creature.
     * The playable-object list can still include the source after its target
     * selection was cancelled, so check the current battlefield before tapping.
     */
    private static boolean canAutoTapManaAbility(GameView view, UUID sourceId, String description) {
        int colon = description.indexOf(':');
        String cost = colon > 0 ? description.substring(0, colon) : description;
        if (!cost.contains("{T}") || cost.matches(".*\\{[0-9WUBRGC]\\}.*")) {
            return false;
        }
        if (!cost.toLowerCase(java.util.Locale.ROOT).contains("tap an untapped creature you control")) {
            return true;
        }
        PlayerView player = view.getMyPlayer();
        return player != null && player.getBattlefield().entrySet().stream()
                .anyMatch(entry -> !entry.getKey().equals(sourceId)
                        && !entry.getValue().isTapped()
                        && entry.getValue().getCardTypes().contains(CardType.CREATURE));
    }

    private boolean handleGamePlayManaAuto(UUID gameId, GameClientMessage message) {
        GameView gameView = message.getGameView();
        updateLastGameView(gameView, "GAME_PLAY_MANA_AUTO");

        String messageText = message.getMessage();
        UUID payingForId = extractPayingForId(messageText);

        List<BridgeManaPlanEntry> plan = processorState.interactionState().manaPlan();
        if (plan != null && !plan.isEmpty()) {
            BridgeManaPlanEntry entry = plan.remove(0);

            if ("tap".equals(entry.type())) {
                processorState.interactionState().setManaPlanAbilityIndex(entry.abilityIndex());
                processorState.interactionState().setManaPlanColor(entry.color());
                UUID targetId = processorServices.shortIds().tryResolve(entry.value());
                if (targetId == null) {
                    logger.warn("[" + username + "] Mana plan: unknown short ID '" + entry.value() + "', cancelling spell");
                    return cancelSpellFromBadManaPlan(gameId, payingForId);
                }
                PlayableObjectsList playableForPlan = gameView != null ? gameView.getCanPlayObjects() : null;
                if (playableForPlan != null) {
                    PlayableObjectStats stats = playableForPlan.getObjects().get(targetId);
                    if (stats != null && !targetId.equals(payingForId) && !processorState.interactionState().failedManaCast(targetId)) {
                        logger.info("[" + username + "] Mana plan: \"" + messageText + "\" -> tapping " + entry.value());
                        processorState.interactionState().resetPoolManaTracking();
                        if (entry.color() != null) {
                            processorState.interactionState().countedColors(payingForId).add(entry.color());
                        }
                        sendUuidOrDie(gameId, targetId, "manaAuto:plan_tap");
                        return true;
                    }
                }
                logger.warn("[" + username + "] Mana plan: tap target " + entry.value() + " not available, cancelling spell");
                return cancelSpellFromBadManaPlan(gameId, payingForId);
            }

            if ("pool".equals(entry.type())) {
                ManaType manaType = ManaType.valueOf(entry.value());
                UUID manaPlayerId = getManaPoolPlayerId(gameId, gameView);
                if (manaPlayerId != null) {
                    logger.info("[" + username + "] Mana plan: \"" + messageText + "\" -> using pool " + manaType);
                    sendManaTypeOrDie(gameId, manaPlayerId, manaType, "manaAuto:plan_pool");
                    return true;
                }
                logger.warn("[" + username + "] Mana plan: pool entry failed (no player ID), cancelling spell");
                return cancelSpellFromBadManaPlan(gameId, payingForId);
            }

            logger.warn("[" + username + "] Mana plan: unknown entry type '" + entry.type() + "', cancelling spell");
            return cancelSpellFromBadManaPlan(gameId, payingForId);
        }

        if (plan != null) {
            if (processorState.interactionState().manaPlanAutoTapFallback()) {
                logger.info("[" + username + "] Mana plan: exhausted, falling through to auto-tap for remaining pips");
                processorState.interactionState().clearManaPlan();
            } else {
                logger.warn("[" + username + "] Mana plan: exhausted with pips remaining, cancelling spell (auto_tap=false)");
                return cancelSpellFromBadManaPlan(gameId, payingForId);
            }
        }

        if (payFromPlan(gameId, gameView, messageText, payingForId)) {
            return true;
        }

        PlayableObjectsList playable = gameView != null ? gameView.getCanPlayObjects() : null;
        if (playable != null && !playable.isEmpty()) {
            var battlefieldOrder = new HashMap<UUID, Integer>();
            if (gameView != null) {
                int order = 0;
                for (PlayerView player : gameView.getPlayers()) {
                    for (UUID permanentId : player.getBattlefield().keySet()) {
                        battlefieldOrder.put(permanentId, order++);
                    }
                }
            }
            var sortedPlayable = new ArrayList<>(playable.getObjects().entrySet());
            sortedPlayable.sort(Comparator.<Map.Entry<UUID, PlayableObjectStats>>comparingInt(entry -> {
                Integer idx = battlefieldOrder.get(entry.getKey());
                return idx != null ? idx : Integer.MAX_VALUE;
            }).thenComparing(entry -> {
                CardView cardView = processorServices.viewLocator().findCardViewById(entry.getKey(), gameView);
                return cardView != null ? processorServices.cardFormatter().safeDisplayName(cardView) : "";
            }).thenComparingInt(entry -> processorServices.viewLocator().getStableShortIdSequence(
                entry.getKey(),
                processorServices.viewLocator().findCardViewById(entry.getKey(), gameView),
                gameView
            )));

            for (Map.Entry<UUID, PlayableObjectStats> entry : sortedPlayable) {
                UUID objectId = entry.getKey();
                if (objectId.equals(payingForId)) {
                    continue;
                }
                if (processorState.interactionState().failedManaCast(objectId)) {
                    continue;
                }
                PlayableObjectStats stats = entry.getValue();
                if (stats.getAllManaAbilityNames().stream()
                        .anyMatch(name -> canAutoTapManaAbility(gameView, objectId, name))) {
                    logger.info("[" + username + "] Mana: \"" + messageText + "\" -> tapping " + objectId.toString().substring(0, 8));
                    processorState.interactionState().resetPoolManaTracking();
                    sendUuidOrDie(gameId, objectId, "manaAuto:tap");
                    return true;
                }
            }
        }

        List<ManaType> poolChoices = getPoolManaChoices(gameView, messageText);
        if (!poolChoices.isEmpty()) {
            UUID manaPlayerId = getManaPoolPlayerId(gameId, gameView);
            boolean canAutoSelectPoolType = poolChoices.size() == 1 || hasExplicitManaSymbol(messageText);
            if (manaPlayerId != null) {
                int poolManaAttempts = processorState.interactionState().recordPoolManaAttempt(payingForId);
                if (poolManaAttempts > MAX_POOL_MANA_ATTEMPTS) {
                    logger.warn("[" + username + "] Mana: \"" + messageText + "\" -> pool payment not progressing after "
                        + poolManaAttempts + " attempts, cancelling spell");
                    processorState.interactionState().resetPoolManaTracking();
                    processorState.interactionState().clearManaPlan();
                    processorState.interactionState().markFailedManaCast(payingForId);
                    processorState.gameLogState().addSystemMessage("[System] Spell cancelled — not enough mana to complete payment.");
                    eventLogger.log("SPELL_CANCELLED", processorState.gameState().currentGameId(), "not enough mana to complete payment");
                    recordBridgeAnswer(null, message, "mana_pool_no_progress", "cancelled the spell: paying from the mana pool made no progress");
                    sendBooleanOrDie(gameId, false, "manaAuto:pool_loop_cancel");
                    return true;
                }

                if (!canAutoSelectPoolType) {
                    logger.info("[" + username + "] Mana: \"" + messageText + "\" -> pool has multiple options, waiting for manual choice");
                    return false;
                }
                ManaType manaType = poolChoices.getFirst();
                logger.info("[" + username + "] Mana: \"" + messageText + "\" -> using pool " + manaType);
                sendManaTypeOrDie(gameId, manaPlayerId, manaType, "manaAuto:pool");
                return true;
            }
            logger.warn("[" + username + "] Mana: couldn't resolve player ID for mana pool payment");
        }

        logger.info("[" + username + "] Mana: \"" + messageText + "\" -> no mana source available, cancelling spell");
        processorState.interactionState().markFailedManaCast(payingForId);
        processorState.interactionState().clearManaPlan();
        processorState.gameLogState().addSystemMessage("[System] Spell cancelled — not enough mana to complete payment.");
        eventLogger.log("SPELL_CANCELLED", processorState.gameState().currentGameId(), "not enough mana to complete payment");
        recordBridgeAnswer(null, message, "mana_no_source", "cancelled the spell: no mana source could pay the rest");
        sendBooleanOrDie(gameId, false, "manaAuto:no_source_cancel");
        return true;
    }
}
