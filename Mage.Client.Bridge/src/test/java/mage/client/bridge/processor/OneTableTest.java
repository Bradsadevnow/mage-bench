package mage.client.bridge.processor;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class OneTableTest {
    @Test
    void aBridgeWithATableRefusesAnyOtherAndOneWithoutTakesWhatComes() {
        UUID mine = UUID.randomUUID(), old = UUID.randomUUID();
        var state = new BridgeGameState();
        assertThat(state.isAnotherTable(old)).isFalse();
        state.expectTable(null);   // hosting, and its own table isn't open yet
        assertThat(state.isAnotherTable(old)).isTrue();
        state.expectTable(mine);
        assertThat(state.isAnotherTable(old)).isTrue();
        assertThat(state.isAnotherTable(mine)).isFalse();
    }
}
