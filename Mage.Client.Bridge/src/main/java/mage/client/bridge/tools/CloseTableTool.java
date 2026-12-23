package mage.client.bridge.tools;

import java.util.List;
import java.util.Map;

import mage.client.bridge.BridgeCallbackHandler;

import static mage.client.bridge.tools.McpToolRegistry.example;
import static mage.client.bridge.tools.McpToolRegistry.json;

public class CloseTableTool {

    public static class Result {
        @ResultField(description = "Whether XMage removed the table")
        public Boolean success;

        @ResultField(description = "The table that was removed")
        public String table_id;
    }

    @Tool(
        name = "close_table",
        description = "End the match on the table this bridge created: XMage removes the table, and a game still running "
            + "on it ends with no winner, CPU seats included. For stopping a game from the client side; "
            + "false when this bridge created no table or it is already gone."
    )
    public static Result execute(BridgeCallbackHandler handler) {
        var tableId = handler.ownedTableId();
        var result = new Result();
        result.success = handler.closeOwnedTable();
        result.table_id = tableId != null ? tableId.toString() : null;
        return result;
    }

    public static List<Map<String, Object>> examples() {
        return List.of(
            example("Removed", json(
                "success", true,
                "table_id", "9f93556a-a702-42ec-b9ec-64c104b20c4f")));
    }
}
