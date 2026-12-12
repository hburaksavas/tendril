package dev.tendril.recorder;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** Parameter values typed in the IDE as text, and result values shown there as text. */
final class Values {

    static final int MAX_CELL = 2000;

    private Values() {
    }

    /**
     * A value typed for a parameter whose type is not known: {@code null}, a number, {@code true}/{@code false}, a
     * {@code 'quoted'} or plain string, or {@code [a, b]} for a list (an {@code IN} parameter).
     */
    static Object guess(String text) {
        String t = text.trim();
        if (t.startsWith("[") && t.endsWith("]")) {
            List<Object> list = new ArrayList<>();
            for (String part : splitList(t.substring(1, t.length() - 1))) {
                list.add(guess(part));
            }
            return list;
        }
        if (t.equalsIgnoreCase("null")) {
            return null;
        }
        if (t.length() >= 2 && (t.startsWith("'") && t.endsWith("'") || t.startsWith("\"") && t.endsWith("\""))) {
            return t.substring(1, t.length() - 1);
        }
        if (t.equals("true") || t.equals("false")) {
            return Boolean.parseBoolean(t);
        }
        if (t.matches("-?\\d{1,18}")) {
            return Long.parseLong(t);
        }
        if (t.matches("-?\\d+\\.\\d+")) {
            return new BigDecimal(t);
        }
        return text;
    }

    /** A value of [type] from text: dates and times by ISO-8601, everything else through Spring's conversion. */
    static Object convert(String text, Class<?> type) {
        String t = text.trim();
        if (type == null || type == Object.class) {
            return guess(text);
        }
        if (t.equalsIgnoreCase("null")) {
            return null;
        }
        if (t.startsWith("[") && t.endsWith("]")) {
            List<Object> list = new ArrayList<>();
            for (String part : splitList(t.substring(1, t.length() - 1))) {
                list.add(convert(part, type));
            }
            return list;
        }
        if (t.length() >= 2 && t.startsWith("'") && t.endsWith("'")) {
            t = t.substring(1, t.length() - 1);
        }
        if (type == LocalDate.class) {
            return LocalDate.parse(t);
        }
        if (type == LocalDateTime.class) {
            return LocalDateTime.parse(t);
        }
        if (type == LocalTime.class) {
            return LocalTime.parse(t);
        }
        if (type == Instant.class) {
            return Instant.parse(t);
        }
        if (type == OffsetDateTime.class) {
            return OffsetDateTime.parse(t);
        }
        if (type == ZonedDateTime.class) {
            return ZonedDateTime.parse(t);
        }
        if (type == UUID.class) {
            return UUID.fromString(t);
        }
        return org.springframework.core.convert.support.DefaultConversionService.getSharedInstance().convert(t, type);
    }

    private static List<String> splitList(String inner) {
        List<String> parts = new ArrayList<>();
        if (inner.isBlank()) {
            return parts;
        }
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (char c : inner.toCharArray()) {
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
                current.append(c);
            } else if (c == '\'' || c == '"') {
                quote = c;
                current.append(c);
            } else if (c == ',') {
                parts.add(current.toString().trim());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        parts.add(current.toString().trim());
        return parts;
    }

    /** A result value as text: null stays null, bytes as hex, long text cut. */
    static String show(Object value) {
        if (value == null) {
            return null;
        }
        String text;
        if (value instanceof byte[] bytes) {
            text = "0x" + HexFormat.of().formatHex(bytes, 0, Math.min(bytes.length, MAX_CELL / 2));
        } else if (value instanceof java.sql.Clob clob) {
            try {
                text = clob.getSubString(1, (int) Math.min(clob.length(), MAX_CELL + 1));
            } catch (java.sql.SQLException e) {
                text = "(clob)";
            }
        } else if (value instanceof java.sql.Blob blob) {
            try {
                text = "(blob, " + blob.length() + " bytes)";
            } catch (java.sql.SQLException e) {
                text = "(blob)";
            }
        } else if (value.getClass().isArray() && !value.getClass().getComponentType().isPrimitive()) {
            text = java.util.Arrays.deepToString((Object[]) value);
        } else {
            text = String.valueOf(value);
        }
        return text.length() > MAX_CELL ? text.substring(0, MAX_CELL) + "…" : text;
    }

    /** The first word of a statement, lower case, after comments and opening parentheses. */
    static String firstWord(String statement) {
        String s = statement.strip();
        while (true) {
            if (s.startsWith("--")) {
                int nl = s.indexOf('\n');
                s = nl < 0 ? "" : s.substring(nl + 1).strip();
            } else if (s.startsWith("/*")) {
                int end = s.indexOf("*/");
                s = end < 0 ? "" : s.substring(end + 2).strip();
            } else if (s.startsWith("(")) {
                s = s.substring(1).strip();
            } else {
                break;
            }
        }
        int i = 0;
        while (i < s.length() && Character.isLetter(s.charAt(i))) {
            i++;
        }
        return s.substring(0, i).toLowerCase(java.util.Locale.ROOT);
    }

    /** Cut-off of how long a statement may run: a little under how long the IDE waits for the answer. */
    static final int TIMEOUT_SECONDS = 50;

    /** A copy of at most one byte more than an event keeps (so that it can still say the body was cut); null stays null. */
    static byte[] cut(byte[] bytes) {
        return bytes == null ? null : java.util.Arrays.copyOf(bytes, Math.min(bytes.length, Config.MAX_BODY + 1));
    }
}
