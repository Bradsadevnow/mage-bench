package mage.client.bridge.processor;

import java.util.List;

public record BridgePublishedQuerySnapshot(
        BridgePublishedActionChoices actionChoices,
        BridgePublishedGameState gameState,
        BridgePublishedGameLog gameLog,
        List<BridgePublishedTransition> transitions
) {
    public static BridgePublishedQuerySnapshot empty() {
        return new BridgePublishedQuerySnapshot(
            BridgePublishedActionChoices.empty(),
            BridgePublishedGameState.unavailable("No game state available yet"),
            BridgePublishedGameLog.empty(),
            List.of()
        );
    }
}
