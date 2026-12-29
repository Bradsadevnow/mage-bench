package mage.client.bridge.processor;

/** `color` is Magic Steve's: "p12:R" names what a source should make, so nobody has to know XMage's ability order. */
public record BridgeManaPlanEntry(String type, String value, Integer abilityIndex, ManaPaymentSolver.Color color) {
    public BridgeManaPlanEntry(String type, String value) {
        this(type, value, null, null);
    }

    public BridgeManaPlanEntry(String type, String value, Integer abilityIndex) {
        this(type, value, abilityIndex, null);
    }
}
