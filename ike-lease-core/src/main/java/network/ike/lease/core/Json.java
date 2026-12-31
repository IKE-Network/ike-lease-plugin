package network.ike.lease.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the JSON that Syncthing's REST API answers with.
 *
 * <p>The core has no dependencies on purpose: {@code lease.sh} runs it as
 * a single jar on the class path. This reader covers what the API sends
 * and nothing more. Objects become {@link Map}, arrays {@link List},
 * whole numbers {@link Long}, other numbers {@link Double}.
 */
final class Json {

    private final String text;
    private int at;

    private Json(String text) {
        this.text = text;
    }

    /**
     * Reads one JSON value.
     *
     * @param text the whole answer
     * @return a map, list, string, number, boolean or {@code null}
     * @throws IOException when the text is not one complete JSON value
     */
    static Object read(String text) throws IOException {
        Json json = new Json(text);
        try {
            Object value = json.value();
            json.skipSpace();
            if (json.at != text.length()) {
                throw json.bad("text after the value");
            }
            return value;
        } catch (StringIndexOutOfBoundsException | NumberFormatException e) {
            throw json.bad("cut short or malformed");
        }
    }

    /**
     * Reads one JSON object.
     *
     * @param text the whole answer
     * @return the object's members
     * @throws IOException when the text is anything but one JSON object
     */
    static Map<?, ?> readObject(String text) throws IOException {
        if (read(text) instanceof Map<?, ?> object) {
            return object;
        }
        throw new IOException("Syncthing's answer is not a JSON object");
    }

    private Object value() throws IOException {
        skipSpace();
        return switch (text.charAt(at)) {
            case '{' -> object();
            case '[' -> array();
            case '"' -> string();
            case 't' -> word("true", Boolean.TRUE);
            case 'f' -> word("false", Boolean.FALSE);
            case 'n' -> word("null", null);
            default -> number();
        };
    }

    private Map<String, Object> object() throws IOException {
        Map<String, Object> members = new LinkedHashMap<>();
        at++;
        skipSpace();
        if (text.charAt(at) == '}') {
            at++;
            return members;
        }
        while (true) {
            skipSpace();
            if (text.charAt(at) != '"') {
                throw bad("a member without a name");
            }
            String name = string();
            skipSpace();
            expect(':');
            members.put(name, value());
            skipSpace();
            if (text.charAt(at) == ',') {
                at++;
                continue;
            }
            expect('}');
            return members;
        }
    }

    private List<Object> array() throws IOException {
        List<Object> items = new ArrayList<>();
        at++;
        skipSpace();
        if (text.charAt(at) == ']') {
            at++;
            return items;
        }
        while (true) {
            items.add(value());
            skipSpace();
            if (text.charAt(at) == ',') {
                at++;
                continue;
            }
            expect(']');
            return items;
        }
    }

    private String string() throws IOException {
        StringBuilder out = new StringBuilder();
        at++;
        while (true) {
            char c = text.charAt(at++);
            if (c == '"') {
                return out.toString();
            }
            if (c != '\\') {
                out.append(c);
                continue;
            }
            char escaped = text.charAt(at++);
            switch (escaped) {
                case 'b' -> out.append('\b');
                case 'f' -> out.append('\f');
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                case 't' -> out.append('\t');
                case 'u' -> {
                    out.append((char) Integer.parseInt(
                            text.substring(at, at + 4), 16));
                    at += 4;
                }
                case '"', '\\', '/' -> out.append(escaped);
                default -> throw bad("an unknown escape");
            }
        }
    }

    private Object number() throws IOException {
        int start = at;
        while (at < text.length()
                && "+-.eE0123456789".indexOf(text.charAt(at)) >= 0) {
            at++;
        }
        if (start == at) {
            throw bad("an unexpected character");
        }
        String digits = text.substring(start, at);
        boolean whole = digits.chars().noneMatch(c -> ".eE".indexOf(c) >= 0);
        if (whole) {
            return Long.parseLong(digits);
        }
        return Double.parseDouble(digits);
    }

    private Object word(String word, Object meaning) throws IOException {
        if (!text.startsWith(word, at)) {
            throw bad("an unknown word");
        }
        at += word.length();
        return meaning;
    }

    private void expect(char c) throws IOException {
        if (text.charAt(at) != c) {
            throw bad("'" + c + "' expected");
        }
        at++;
    }

    private void skipSpace() {
        while (at < text.length()
                && Character.isWhitespace(text.charAt(at))) {
            at++;
        }
    }

    private IOException bad(String what) {
        return new IOException("Syncthing's answer is not readable JSON: "
                + what + " at character " + at);
    }
}
