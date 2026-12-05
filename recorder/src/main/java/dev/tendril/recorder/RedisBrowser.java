package dev.tendril.recorder;

import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.connection.DataType;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.zset.Tuple;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.serializer.RedisSerializer;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Redis through the application's own connection: find keys ({@code SCAN}, never {@code KEYS}), read a value of any
 * type with its TTL, and change strings, hash fields and TTLs or delete keys. Bytes that are not UTF-8 text are shown
 * through the application's {@link RedisTemplate} serializers when they can read them (JDK serialization, for one), and
 * such values cannot be edited here.
 */
final class RedisBrowser {

    static final int MAX_KEYS = 500;
    static final int MAX_ITEMS = 500;

    private RedisBrowser() {
    }

    static String handle(ApplicationContext context, Map<String, String> form) {
        Map<String, RedisConnectionFactory> factories = context.getBeansOfType(RedisConnectionFactory.class);
        if (factories.isEmpty()) {
            throw new IllegalStateException("The application has no Redis connection");
        }
        RedisConnectionFactory factory = factories.values().iterator().next();
        String op = form.getOrDefault("op", "scan");
        try (RedisConnection connection = factory.getConnection()) {
            return switch (op) {
                case "scan" -> scan(connection, form.getOrDefault("pattern", "*"));
                case "get" -> get(context, connection, key(form));
                case "set" -> set(connection, key(form), form.getOrDefault("value", ""));
                case "hset" -> {
                    connection.hashCommands().hSet(key(form), bytes(form.get("field")), bytes(form.getOrDefault("value", "")));
                    yield get(context, connection, key(form));
                }
                case "hdel" -> {
                    connection.hashCommands().hDel(key(form), bytes(form.get("field")));
                    yield get(context, connection, key(form));
                }
                case "expire" -> {
                    long seconds = Long.parseLong(form.getOrDefault("ttl", "-1").trim());
                    if (seconds < 0) {
                        connection.keyCommands().persist(key(form));
                    } else {
                        connection.keyCommands().expire(key(form), seconds);
                    }
                    yield get(context, connection, key(form));
                }
                case "del" -> Json.object().num("deleted", nullToZero(connection.keyCommands().del(key(form)))).build();
                default -> throw new IllegalArgumentException("unknown operation '" + op + "'");
            };
        }
    }

    private static byte[] key(Map<String, String> form) {
        String key = form.get("key");
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("No key");
        }
        return bytes(key);
    }

    private static byte[] bytes(String text) {
        if (text == null) {
            throw new IllegalArgumentException("No field");
        }
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String scan(RedisConnection connection, String pattern) {
        List<List<String>> keys = new ArrayList<>();
        boolean truncated = false;
        ScanOptions options = ScanOptions.scanOptions().match(pattern.isBlank() ? "*" : pattern).count(1000).build();
        try (Cursor<byte[]> cursor = connection.keyCommands().scan(options)) {
            while (cursor.hasNext()) {
                if (keys.size() == MAX_KEYS) {
                    truncated = true;
                    break;
                }
                byte[] key = cursor.next();
                DataType type = connection.keyCommands().type(key);
                keys.add(java.util.Arrays.asList(new String(key, StandardCharsets.UTF_8),
                        type == null ? "none" : type.code(), String.valueOf(connection.keyCommands().ttl(key))));
            }
        }
        keys.sort(java.util.Comparator.comparing(k -> k.get(0)));
        return Json.object().raw("keys", Json.rows(keys)).bool("truncated", truncated).build();
    }

    static String get(ApplicationContext context, RedisConnection connection, byte[] key) {
        DataType type = connection.keyCommands().type(key);
        Json out = Json.object().str("key", new String(key, StandardCharsets.UTF_8));
        if (type == null || type == DataType.NONE) {
            return out.str("type", "none").build();
        }
        out.str("type", type.code()).num("ttl", nullToZero(connection.keyCommands().ttl(key)));
        Decoder decoder = new Decoder(context);
        switch (type) {
            case STRING -> {
                Shown value = decoder.value(connection.stringCommands().get(key), false);
                out.str("value", value.text).bool("editable", value.editable).str("decodedBy", value.decodedBy);
            }
            case HASH -> {
                List<List<String>> rows = new ArrayList<>();
                boolean editable = true;
                Map<byte[], byte[]> entries = connection.hashCommands().hGetAll(key);
                if (entries != null) {
                    for (Map.Entry<byte[], byte[]> e : entries.entrySet()) {
                        if (rows.size() == MAX_ITEMS) {
                            break;
                        }
                        Shown field = decoder.key(e.getKey());
                        Shown value = decoder.value(e.getValue(), true);
                        editable &= field.editable && value.editable;
                        rows.add(java.util.Arrays.asList(field.text, value.text));
                    }
                }
                rows.sort(java.util.Comparator.comparing(r -> String.valueOf(r.get(0))));
                out.raw("columns", Json.strings(List.of("field", "value"))).raw("rows", Json.rows(rows))
                        .num("size", nullToZero(connection.hashCommands().hLen(key))).bool("editable", editable);
            }
            case LIST -> {
                List<List<String>> rows = new ArrayList<>();
                List<byte[]> items = connection.listCommands().lRange(key, 0, MAX_ITEMS - 1);
                int index = 0;
                for (byte[] item : items == null ? List.<byte[]>of() : items) {
                    rows.add(java.util.Arrays.asList(String.valueOf(index++), decoder.value(item, false).text));
                }
                out.raw("columns", Json.strings(List.of("index", "value"))).raw("rows", Json.rows(rows))
                        .num("size", nullToZero(connection.listCommands().lLen(key)));
            }
            case SET -> {
                List<List<String>> rows = new ArrayList<>();
                try (Cursor<byte[]> cursor = connection.setCommands().sScan(key, ScanOptions.scanOptions().count(1000).build())) {
                    while (cursor.hasNext() && rows.size() < MAX_ITEMS) {
                        rows.add(java.util.Arrays.asList(decoder.value(cursor.next(), false).text));
                    }
                }
                out.raw("columns", Json.strings(List.of("member"))).raw("rows", Json.rows(rows))
                        .num("size", nullToZero(connection.setCommands().sCard(key)));
            }
            case ZSET -> {
                List<List<String>> rows = new ArrayList<>();
                var tuples = connection.zSetCommands().zRangeWithScores(key, 0, MAX_ITEMS - 1);
                for (Tuple tuple : tuples == null ? java.util.Set.<Tuple>of() : tuples) {
                    rows.add(java.util.Arrays.asList(String.valueOf(tuple.getScore()), decoder.value(tuple.getValue(), false).text));
                }
                out.raw("columns", Json.strings(List.of("score", "member"))).raw("rows", Json.rows(rows))
                        .num("size", nullToZero(connection.zSetCommands().zCard(key)));
            }
            default -> out.str("value", "(" + type.code() + " values are not shown)").bool("editable", false);
        }
        return out.build();
    }

    /** Sets a string value and keeps the TTL the key had. */
    private static String set(RedisConnection connection, byte[] key, String value) {
        Long ttl = connection.keyCommands().pTtl(key);
        connection.stringCommands().set(key, value.getBytes(StandardCharsets.UTF_8));
        if (ttl != null && ttl > 0) {
            connection.keyCommands().pExpire(key, ttl);
        }
        return Json.object().str("result", "saved").build();
    }

    private static long nullToZero(Long value) {
        return value == null ? 0 : value;
    }

    /** A value as shown: its text, whether saving that text back gives the same bytes, and who read it. */
    record Shown(String text, boolean editable, String decodedBy) {
    }

    /** UTF-8 text when the bytes are text, else what the application's own serializers make of them, else hex. */
    static final class Decoder {
        private final List<RedisSerializer<?>> valueSerializers = new ArrayList<>();
        private final List<RedisSerializer<?>> hashSerializers = new ArrayList<>();

        Decoder(ApplicationContext context) {
            try {
                for (RedisTemplate<?, ?> template : context.getBeansOfType(RedisTemplate.class).values()) {
                    if (template.getValueSerializer() != null) {
                        valueSerializers.add(template.getValueSerializer());
                    }
                    if (template.getHashValueSerializer() != null) {
                        hashSerializers.add(template.getHashValueSerializer());
                    }
                }
            } catch (RuntimeException ignored) {
                // no template: text and hex only
            }
        }

        Shown key(byte[] bytes) {
            return value(bytes, false);
        }

        Shown value(byte[] bytes, boolean hash) {
            if (bytes == null) {
                return new Shown(null, true, null);
            }
            String text = utf8(bytes);
            if (text != null) {
                return new Shown(cut(text), text.length() <= Values.MAX_CELL * 50, null);
            }
            for (RedisSerializer<?> serializer : hash ? hashSerializers : valueSerializers) {
                try {
                    Object value = serializer.deserialize(bytes);
                    if (value != null) {
                        return new Shown(cut(String.valueOf(value)), false, serializer.getClass().getSimpleName());
                    }
                } catch (RuntimeException ignored) {
                    // not this serializer's format
                }
            }
            return new Shown(Values.show(bytes), false, "hex");
        }

        private static String cut(String text) {
            int max = Values.MAX_CELL * 50;
            return text.length() > max ? text.substring(0, max) + "…" : text;
        }

        /** The bytes as text, or null when they are not valid UTF-8 or hold control characters. */
        static String utf8(byte[] bytes) {
            try {
                String text = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes)).toString();
                for (int i = 0; i < text.length(); i++) {
                    char c = text.charAt(i);
                    if (c < 0x20 && c != '\n' && c != '\r' && c != '\t') {
                        return null;
                    }
                }
                return text;
            } catch (CharacterCodingException e) {
                return null;
            }
        }
    }
}
