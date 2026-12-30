package mage.client.bridge.processor;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OwnLossTest {
    private static final String STEVEN = "<font color='#20B2AA'>Steven</font> has lost the game.";

    @Test
    void anotherPlayersLossIsNeverYoursWhenTheirNameHoldsYours() {
        assertThat(BridgeCallbackProcessorService.isOwnLoss(STEVEN, "Steven")).isTrue();
        assertThat(BridgeCallbackProcessorService.isOwnLoss(STEVEN, "Steve")).isFalse();
        assertThat(BridgeCallbackProcessorService.isOwnLoss("MagicSteve has lost the game.", "Steve")).isFalse();
        assertThat(BridgeCallbackProcessorService.isOwnLoss("GemmaB has lost the game.", "Gemma")).isFalse();
    }

    @Test
    void otherNewsIsNotALoss() {
        assertThat(BridgeCallbackProcessorService.isOwnLoss("Gemma has won the game", "Gemma")).isFalse();
        assertThat(BridgeCallbackProcessorService.isOwnLoss("Gemma attacks Codex. Codex has lost the game.", "Gemma")).isFalse();
        assertThat(BridgeCallbackProcessorService.isOwnLoss(null, "Gemma")).isFalse();
    }
}
