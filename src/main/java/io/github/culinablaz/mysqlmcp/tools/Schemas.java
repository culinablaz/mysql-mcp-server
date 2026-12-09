package io.github.culinablaz.mysqlmcp.tools;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Small builders for JSON Schema fragments. Descriptions stay short: tool lists cost tokens. */
final class Schemas {

    private Schemas() {
    }

    static Map<String, Object> object(Map<String, Object> properties, String... required) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "object");
        s.put("properties", properties);
        if (required.length > 0) {
            s.put("required", List.of(required));
        }
        s.put("additionalProperties", false);
        return s;
    }

    /**
     * The required arguments of a read tool: {@code connection} first, unless there is only one
     * connection to choose, which {@link AbstractTool.Invocation#readConnection} then uses.
     */
    static String[] readRequired(List<String> connections, String... others) {
        if (connections.size() == 1) {
            return others;
        }
        String[] out = new String[others.length + 1];
        out[0] = "connection";
        System.arraycopy(others, 0, out, 1, others.length);
        return out;
    }

    /** An output object schema; extra properties are allowed so the server can add fields later. */
    static Map<String, Object> output(Map<String, Object> properties, String... required) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "object");
        s.put("properties", properties);
        if (required.length > 0) {
            s.put("required", List.of(required));
        }
        return s;
    }

    static Map<String, Object> props(Object... keyValues) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            m.put((String) keyValues[i], keyValues[i + 1]);
        }
        return m;
    }

    static Map<String, Object> string(String description) {
        return withDescription(Map.of("type", "string"), description);
    }

    static Map<String, Object> enumOf(String description, List<String> values) {
        return withDescription(Map.of("type", "string", "enum", values), description);
    }

    static Map<String, Object> enumOf(String description, String... values) {
        return enumOf(description, Arrays.asList(values));
    }

    static Map<String, Object> integer(String description, int min, int max) {
        return withDescription(Map.of("type", "integer", "minimum", min, "maximum", max), description);
    }

    static Map<String, Object> bool(String description) {
        return withDescription(Map.of("type", "boolean"), description);
    }

    static Map<String, Object> type(String type) {
        return Map.of("type", type);
    }

    static Map<String, Object> arrayOf(Map<String, Object> items) {
        return Map.of("type", "array", "items", items);
    }

    private static Map<String, Object> withDescription(Map<String, Object> base, String description) {
        Map<String, Object> m = new LinkedHashMap<>(base);
        if (description != null) {
            m.put("description", description);
        }
        return m;
    }
}
