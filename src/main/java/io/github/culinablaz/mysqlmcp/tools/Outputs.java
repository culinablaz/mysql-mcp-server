package io.github.culinablaz.mysqlmcp.tools;

import java.util.Map;

/** Output schemas shared by several tools. */
final class Outputs {

    /** {@code {columns: [{name, type}], rows: [[...]], truncated, rowCount, elapsedMs}} */
    static final Map<String, Object> ROWS = Schemas.output(Schemas.props(
            "columns", Schemas.arrayOf(Schemas.output(Schemas.props(
                    "name", Schemas.type("string"),
                    "type", Schemas.type("string")), "name", "type")),
            "rows", Schemas.arrayOf(Schemas.type("array")),
            "truncated", Schemas.type("boolean"),
            "rowCount", Schemas.type("integer"),
            "elapsedMs", Schemas.type("integer")),
            "columns", "rows", "truncated", "rowCount", "elapsedMs");

    private Outputs() {
    }
}
