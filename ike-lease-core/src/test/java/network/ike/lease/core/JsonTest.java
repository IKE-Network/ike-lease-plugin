package network.ike.lease.core;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The JSON reader, on the shapes Syncthing's REST API sends. */
class JsonTest {

    @Test
    void readsWhatTheStatusCallSends() throws IOException {
        Map<?, ?> status = Json.readObject("""
                {
                  "error": "",
                  "needFiles": 0,
                  "remoteSequence": { "OUPGGCO-TVBEDVZ": 14949729 },
                  "ratio": -1.5e2,
                  "watch": null,
                  "ok": true, "bad": false
                }
                """);

        assertEquals("", status.get("error"));
        assertEquals(0L, status.get("needFiles"));
        assertEquals(Map.of("OUPGGCO-TVBEDVZ", 14949729L),
                status.get("remoteSequence"));
        assertEquals(-150.0, status.get("ratio"));
        assertNull(status.get("watch"));
        assertEquals(true, status.get("ok"));
        assertEquals(false, status.get("bad"));
    }

    @Test
    void readsNestedListsAndEscapes() throws IOException {
        assertEquals(List.of(List.of(), Map.of(), "a\"b\\c/\n\t\ua789é"),
                Json.read("[[], {}, \"a\\\"b\\\\c\\/\\n\\t\\ua789é\"]"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "[1,", "\"open", "{\"a\" 1}", "{1:2}",
            "nul", "[1] 2", "\"\\x\"", "\"\\u12\"", "--1", "<html>"})
    void refusesWhatIsNotOneValue(String text) {
        assertThrows(IOException.class, () -> Json.read(text));
    }

    @Test
    void refusesAnotherValueWhereAnObjectIsNeeded() {
        assertThrows(IOException.class, () -> Json.readObject("[1]"));
    }
}
