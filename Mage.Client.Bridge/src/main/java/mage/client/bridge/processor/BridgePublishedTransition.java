package mage.client.bridge.processor;

import java.util.List;
import java.util.Map;

public record BridgePublishedTransition(
        BridgePublishedGameState state,
        List<Map<String, Object>> events
) {
}
