package nanometer.json;

import org.jspecify.annotations.Nullable;

/**
 * The one JSON primitive the hand-written serializers need. Six classes each carried a private copy
 * that escaped quotes and backslashes and nothing else, so a tab in a query result produced a
 * document no parser accepts.
 */
public final class Json {

    private Json() {
    }

    /** Escapes {@code s} for use between double quotes; {@code null} becomes the empty string. */
    public static String escape(@Nullable String s) {
        if (s == null) {
            return "";
        }
        StringBuilder out = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean plain = c >= ' ' && c != '"' && c != '\\';
            if (plain) {
                if (out != null) {
                    out.append(c);
                }
                continue;
            }
            if (out == null) {
                out = new StringBuilder(s.length() + 16).append(s, 0, i);
            }
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append("\\u00").append(Character.forDigit(c >> 4, 16))
                        .append(Character.forDigit(c & 0xF, 16));
            }
        }
        return out == null ? s : out.toString();
    }
}
