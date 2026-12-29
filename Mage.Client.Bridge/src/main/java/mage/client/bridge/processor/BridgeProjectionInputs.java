package mage.client.bridge.processor;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public record BridgeProjectionInputs(
        UUID currentPlayerId,
        Set<UUID> failedManaCasts,
        List<Map<String, Object>> looked
) {
    public boolean failedManaCast(UUID objectId) {
        return objectId != null && failedManaCasts.contains(objectId);
    }
}
