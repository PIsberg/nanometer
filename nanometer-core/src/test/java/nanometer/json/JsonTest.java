package nanometer.json;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class JsonTest {

    @Test
    public void everythingAStringMayNotContainIsEscaped() {
        assertEquals("a\\\"b\\\\c", Json.escape("a\"b\\c"));
        assertEquals("1\\n2\\t3\\r4", Json.escape("1\n2\t3\r4"));
        for (char c = 0; c < ' '; c++) {
            String escaped = Json.escape(String.valueOf(c));
            assertTrue(escaped.startsWith("\\") && escaped.chars().allMatch(e -> e >= ' '),
                    "character " + (int) c + " became " + escaped);
        }
    }

    @Test
    public void everythingElseIsLeftAlone() {
        assertEquals("com.example.Größe$1 日本", Json.escape("com.example.Größe$1 日本"));
        assertEquals("", Json.escape(null));
    }
}
