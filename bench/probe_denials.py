#!/usr/bin/env python3
"""False-denial probe: runs a corpus of statements an agent plausibly writes against the live server.

Each case says whether the server *should* run it ("allow") or refuse it ("deny": masked columns, blocked
tables, writes in a read tool...). The probe reports:
  - false denials: an "allow" case the policy rejected ("Rejected: ..."), per connection;
  - false allows: a "deny" case that ran (a security bug);
  - database errors (the server's SQL dialect does not support the statement; not the policy's fault).

Read cases run on four connections: open_mysql / open_maria (no masks, no blocked tables: only the SQL rules
apply) and shop / shop_rw (masks on email and password_hash, api_tokens rows blocked). Write cases run on
rw_mysql and shop_rw (same masks) as dry runs, so nothing changes.

Usage: python3 probe_denials.py [--json out.json]
"""
import json
import sys

import mcp_client

A, D = "allow", "deny"
BOTH, MY, MA = "both", "mysql", "mariadb"

# (category, sql, expect, servers)
READS = [
    # --- everyday SELECTs, the way agents write them
    ("basic", "SELECT COUNT(*) FROM customers", A, BOTH),
    ("basic", "SELECT COUNT(*) AS total FROM orders;", A, BOTH),
    ("basic", "SELECT COUNT(*) FROM orders;\n", A, BOTH),
    ("basic", "-- How many orders per status?\nSELECT status, COUNT(*) FROM orders GROUP BY status", A, BOTH),
    ("basic", "/* top customers */ SELECT customer_id, SUM(total) FROM orders GROUP BY customer_id ORDER BY 2 DESC LIMIT 5", A, BOTH),
    ("basic", "SELECT id, name, country FROM customers ORDER BY created_at DESC LIMIT 10 OFFSET 20", A, BOTH),
    ("basic", "SELECT * FROM customers WHERE id = 1", A, BOTH),
    ("basic", "SELECT c.* FROM customers c WHERE c.country = 'SI' LIMIT 5", A, BOTH),
    ("basic", "select distinct country from customers order by country", A, BOTH),
    ("basic", "SELECT `o`.`id`, `o`.`total` FROM `shop`.`orders` AS `o` LIMIT 3", A, BOTH),
    ("basic", "SELECT id AS \"Order ID\", total AS \"Total\" FROM orders LIMIT 3", A, BOTH),
    ("basic", "SELECT * FROM orders WHERE status IN ('pending', 'shipped') AND ordered_at BETWEEN '2025-01-01' AND '2025-12-31' LIMIT 5", A, BOTH),
    ("basic", "SELECT * FROM v_order_summary WHERE country = 'DE' LIMIT 5", A, BOTH),
    ("basic", "SELECT o.id, c.name FROM orders o LEFT JOIN customers c ON c.id = o.customer_id WHERE o.id < 5", A, BOTH),
    ("basic", "SELECT o.id, p.sku FROM orders o JOIN order_items oi ON oi.order_id = o.id JOIN products p ON p.id = oi.product_id LIMIT 1", A, BOTH),
    ("basic", "SELECT p.name, c.name FROM products p, categories c WHERE p.category_id = c.id LIMIT 3", A, BOTH),
    ("basic", "SELECT * FROM orders ORDER BY FIELD(status, 'pending', 'shipped', 'delivered', 'cancelled') LIMIT 3", A, BOTH),
    ("basic", "SELECT customer_id, COUNT(*) n FROM orders GROUP BY customer_id HAVING COUNT(*) > 10 ORDER BY n DESC", A, BOTH),
    ("basic", "SELECT COUNT(DISTINCT customer_id) FROM orders WHERE YEAR(ordered_at) = 2025", A, BOTH),
    ("basic", "SELECT 'a;b' AS semi, '--not a comment' AS dashes, '/* nor this */' AS block", A, BOTH),
    ("basic", "SELECT name FROM employees WHERE name = 'O''Brien'", A, BOTH),
    # --- strings with backslashes (agents often escape this way)
    ("strings", "SELECT name FROM employees WHERE name LIKE '%O\\'Brien%'", A, BOTH),
    ("strings", "SELECT name FROM products WHERE name REGEXP '^Phone [0-9]+$' LIMIT 3", A, BOTH),
    ("strings", "SELECT name FROM products WHERE name REGEXP '\\\\d{3}' LIMIT 3", A, BOTH),
    ("strings", "SELECT sku FROM products WHERE sku LIKE 'SKU\\_00%' LIMIT 3", A, BOTH),
    ("strings", "SELECT REPLACE(name, ' ', '_') FROM products LIMIT 3", A, BOTH),
    ("strings", "SELECT INSERT(sku, 1, 4, 'ITEM-') FROM products LIMIT 3", A, BOTH),
    ("strings", "SELECT LEFT(name, 3), RIGHT(sku, 2), SUBSTRING_INDEX(name, ' ', 1) FROM products LIMIT 3", A, BOTH),
    ("strings", "SELECT GROUP_CONCAT(DISTINCT country ORDER BY country SEPARATOR ', ') FROM customers", A, BOTH),
    ("strings", "SELECT CONCAT_WS(' - ', sku, name), FORMAT(price, 2), LPAD(id, 5, '0') FROM products LIMIT 3", A, BOTH),
    ("strings", "SELECT CONVERT(name USING utf8mb4), CAST(price AS CHAR), CAST(price AS DECIMAL(10,1)) FROM products LIMIT 3", A, BOTH),
    ("strings", "SELECT REGEXP_REPLACE(name, '[0-9]+', '#'), REGEXP_SUBSTR(sku, '[0-9]+') FROM products LIMIT 3", A, BOTH),
    ("strings", "SELECT name FROM products WHERE name RLIKE 'Pan|Hose' LIMIT 3", A, BOTH),
    ("strings", "SELECT 'line1\\nline2' AS s", A, BOTH),
    # --- numbers and functions whose names are also statements
    ("functions", "SELECT TRUNCATE(price, 0), ROUND(price * 1.22, 2), MOD(id, 7), id DIV 3 FROM products LIMIT 3", A, BOTH),
    ("functions", "SELECT IF(active, 'yes', 'no'), IFNULL(shipped_at, 'n/a'), COALESCE(shipped_at, ordered_at), NULLIF(total, 0) FROM orders o JOIN products p ON p.id = o.id LIMIT 3", A, BOTH),
    ("functions", "SELECT GREATEST(1, 2), LEAST(3, 4), ABS(-1), CEIL(1.2), FLOOR(1.8), POW(2, 10), SQRT(16)", A, BOTH),
    ("functions", "SELECT AVG(total), STDDEV(total), VARIANCE(total), MIN(total), MAX(total) FROM orders", A, BOTH),
    ("functions", "SELECT MD5(sku), SHA2(sku, 256), CRC32(sku), HEX(id), UUID() IS NOT NULL FROM products LIMIT 2", A, BOTH),
    ("functions", "SELECT DATABASE(), SCHEMA(), VERSION(), CURRENT_USER(), USER(), CONNECTION_ID()", A, BOTH),
    ("functions", "SELECT @@version, @@sql_mode, @@time_zone, @@session.transaction_isolation", A, MY),
    ("functions", "SELECT @@version, @@sql_mode, @@time_zone, @@tx_isolation", A, MA),
    ("functions", "SELECT ROW_COUNT(), LAST_INSERT_ID(), FOUND_ROWS()", A, BOTH),
    ("functions", "SELECT RAND(42) < 2, FIND_IN_SET('b', 'a,b,c'), ELT(2, 'x', 'y'), INET_ATON('10.0.0.1')", A, BOTH),
    ("functions", "SELECT CHARSET(name), COLLATION(name) FROM products LIMIT 1", A, BOTH),
    # --- dates
    ("dates", "SELECT DATE_FORMAT(ordered_at, '%Y-%m') AS month, COUNT(*) FROM orders GROUP BY month ORDER BY month", A, BOTH),
    ("dates", "SELECT EXTRACT(YEAR_MONTH FROM ordered_at) ym, COUNT(*) FROM orders GROUP BY ym LIMIT 3", A, BOTH),
    ("dates", "SELECT AVG(TIMESTAMPDIFF(HOUR, ordered_at, shipped_at)), AVG(DATEDIFF(shipped_at, ordered_at)) FROM orders WHERE shipped_at IS NOT NULL", A, BOTH),
    ("dates", "SELECT COUNT(*) FROM orders WHERE ordered_at >= DATE_SUB(CURDATE(), INTERVAL 30 DAY)", A, BOTH),
    ("dates", "SELECT COUNT(*) FROM orders WHERE ordered_at >= NOW() - INTERVAL 1 YEAR", A, BOTH),
    ("dates", "SELECT LAST_DAY('2025-02-10'), STR_TO_DATE('10.02.2025', '%d.%m.%Y'), WEEK(NOW()), YEARWEEK(NOW()), UNIX_TIMESTAMP('2025-01-01')", A, BOTH),
    ("dates", "SELECT DATE(ordered_at) d, COUNT(*) FROM orders WHERE DATE(ordered_at) = '2025-03-01' GROUP BY d", A, BOTH),
    ("dates", "SELECT CURRENT_DATE, CURRENT_TIMESTAMP, CURDATE() + INTERVAL 1 DAY, DAYNAME(NOW()), QUARTER(NOW())", A, BOTH),
    # --- grouping, windows, CTEs
    ("analytics", "SELECT status, COUNT(*) FROM orders GROUP BY status WITH ROLLUP", A, BOTH),
    ("analytics", "SELECT status, GROUPING(status), COUNT(*) FROM orders GROUP BY status WITH ROLLUP", A, MY),
    ("analytics", "SELECT customer_id, ANY_VALUE(status), COUNT(*) FROM orders GROUP BY customer_id LIMIT 3", A, MY),
    ("analytics", "SELECT id, total, RANK() OVER (ORDER BY total DESC) r, NTILE(4) OVER (ORDER BY total) q FROM orders LIMIT 5", A, BOTH),
    ("analytics", "SELECT customer_id, ordered_at, LAG(ordered_at) OVER (PARTITION BY customer_id ORDER BY ordered_at) prev FROM orders LIMIT 5", A, BOTH),
    ("analytics", "SELECT id, SUM(total) OVER w running, AVG(total) OVER (ORDER BY ordered_at ROWS BETWEEN 6 PRECEDING AND CURRENT ROW) avg7 FROM orders WINDOW w AS (ORDER BY ordered_at) LIMIT 5", A, BOTH),
    ("analytics", "SELECT id, PERCENT_RANK() OVER (ORDER BY total), CUME_DIST() OVER (ORDER BY total), FIRST_VALUE(id) OVER (ORDER BY total) FROM orders LIMIT 3", A, BOTH),
    ("analytics", "WITH monthly AS (SELECT DATE_FORMAT(ordered_at, '%Y-%m') m, SUM(total) rev FROM orders GROUP BY m), ranked AS (SELECT m, rev, RANK() OVER (ORDER BY rev DESC) r FROM monthly) SELECT * FROM ranked WHERE r <= 3", A, BOTH),
    ("analytics", "WITH RECURSIVE sub AS (SELECT id, name, 0 depth FROM employees WHERE name = 'Ana Novak' UNION ALL SELECT e.id, e.name, s.depth + 1 FROM employees e JOIN sub s ON e.manager_id = s.id) SELECT COUNT(*) - 1 FROM sub", A, BOTH),
    ("analytics", "WITH RECURSIVE tree AS (SELECT id, name, CAST(name AS CHAR(200)) path FROM categories WHERE parent_id IS NULL UNION ALL SELECT c.id, c.name, CONCAT(t.path, ' > ', c.name) FROM categories c JOIN tree t ON c.parent_id = t.id) SELECT * FROM tree ORDER BY path", A, BOTH),
    ("analytics", "SELECT c.id, last.ordered_at FROM customers c JOIN LATERAL (SELECT ordered_at FROM orders o WHERE o.customer_id = c.id ORDER BY ordered_at DESC LIMIT 1) last ON TRUE LIMIT 3", A, MY),
    ("analytics", "SELECT customer_id FROM orders WHERE status = 'delivered' INTERSECT SELECT customer_id FROM reviews", A, BOTH),
    ("analytics", "SELECT id FROM customers EXCEPT SELECT customer_id FROM orders", A, BOTH),
    ("analytics", "SELECT MEDIAN(total) OVER () FROM orders LIMIT 1", A, MA),
    ("analytics", "SELECT DISTINCT PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY total) OVER () FROM orders", A, MA),
    # --- subqueries
    ("subqueries", "SELECT COUNT(*) FROM customers c WHERE NOT EXISTS (SELECT 1 FROM orders o WHERE o.customer_id = c.id)", A, BOTH),
    ("subqueries", "SELECT COUNT(*) FROM orders o WHERE EXISTS (SELECT * FROM reviews r WHERE r.customer_id = o.customer_id)", A, BOTH),
    ("subqueries", "SELECT COUNT(*) FROM orders o WHERE EXISTS (SELECT * FROM customers c WHERE c.id = o.customer_id AND c.country = 'DE')", A, BOTH),
    ("subqueries", "SELECT id, (SELECT COUNT(*) FROM order_items oi WHERE oi.order_id = o.id) items FROM orders o LIMIT 3", A, BOTH),
    ("subqueries", "SELECT * FROM (SELECT customer_id, SUM(total) s FROM orders GROUP BY customer_id) t ORDER BY s DESC LIMIT 3", A, BOTH),
    ("subqueries", "SELECT * FROM (SELECT id, name, country FROM customers) t LIMIT 3", A, BOTH),
    ("subqueries", "SELECT COUNT(*) FROM order_items WHERE (order_id, product_id) IN (SELECT order_id, product_id FROM order_items WHERE qty > 3)", A, BOTH),
    ("subqueries", "SELECT name FROM customers WHERE id IN (SELECT customer_id FROM orders GROUP BY customer_id HAVING SUM(total) > 15000)", A, BOTH),
    # --- JSON
    ("json", "SELECT attributes->>'$.color' color, COUNT(*) FROM products GROUP BY color", A, MY),
    ("json", "SELECT JSON_UNQUOTE(JSON_EXTRACT(attributes, '$.color')) color, COUNT(*) FROM products GROUP BY color", A, BOTH),
    ("json", "SELECT COUNT(*) FROM products WHERE JSON_EXTRACT(attributes, '$.color') = 'red'", A, BOTH),
    ("json", "SELECT COUNT(*) FROM products WHERE JSON_CONTAINS(attributes, '\"red\"', '$.color')", A, BOTH),
    ("json", "SELECT JSON_ARRAYAGG(sku), JSON_OBJECTAGG(sku, price) FROM products WHERE id < 4", A, BOTH),
    ("json", "SELECT jt.device, COUNT(*) FROM events, JSON_TABLE(payload, '$' COLUMNS (device VARCHAR(10) PATH '$.device')) jt GROUP BY jt.device", A, BOTH),
    ("json", "SELECT JSON_VALUE(payload, '$.device'), JSON_KEYS(payload) FROM events LIMIT 2", A, BOTH),
    ("json", "SELECT JSON_DETAILED(payload) FROM events LIMIT 1", A, MA),
    # --- other read statements
    ("other", "TABLE categories", A, MY),
    ("other", "TABLE categories ORDER BY id LIMIT 3", A, MY),
    ("other", "VALUES ROW(1, 'a'), ROW(2, 'b')", A, MY),
    ("other", "VALUES (1, 'a'), (2, 'b')", A, MA),
    ("other", "SELECT 1 FROM DUAL", A, BOTH),
    ("other", "SELECT SQL_NO_CACHE COUNT(*) FROM orders", A, MA),
    ("other", "SELECT STRAIGHT_JOIN COUNT(*) FROM orders o JOIN customers c ON c.id = o.customer_id", A, BOTH),
    ("other", "SELECT * FROM orders FORCE INDEX (idx_orders_customer) WHERE customer_id = 5", A, BOTH),
    ("other", "SELECT /*+ MAX_EXECUTION_TIME(5000) */ COUNT(*) FROM orders", A, MY),
    ("other", "SELECT /*+ NO_INDEX_MERGE(orders) */ COUNT(*) FROM orders", A, MY),
    ("other", "SELECT * FROM seq_1_to_5", A, MA),
    # --- metadata and SHOW
    ("metadata", "SHOW TABLES", A, BOTH),
    ("metadata", "SHOW FULL TABLES", A, BOTH),
    ("metadata", "SHOW DATABASES", A, BOTH),
    ("metadata", "SHOW COLUMNS FROM orders", A, BOTH),
    ("metadata", "SHOW FULL COLUMNS FROM customers", A, BOTH),
    ("metadata", "SHOW COLUMNS FROM orders FROM shop", A, BOTH),
    ("metadata", "SHOW INDEX FROM orders", A, BOTH),
    ("metadata", "SHOW KEYS FROM order_items", A, BOTH),
    ("metadata", "SHOW CREATE TABLE orders", A, BOTH),
    ("metadata", "SHOW CREATE VIEW v_order_summary", A, BOTH),
    ("metadata", "SHOW TABLE STATUS", A, BOTH),
    ("metadata", "SHOW TABLE STATUS LIKE 'orders'", A, BOTH),
    ("metadata", "SHOW VARIABLES LIKE 'max_connections'", A, BOTH),
    ("metadata", "SHOW GLOBAL VARIABLES LIKE 'innodb_buffer_pool_size'", A, BOTH),
    ("metadata", "SHOW STATUS LIKE 'Uptime'", A, BOTH),
    ("metadata", "SHOW GRANTS", A, BOTH),
    ("metadata", "SHOW WARNINGS", A, BOTH),
    ("metadata", "SHOW ENGINES", A, BOTH),
    ("metadata", "SHOW TRIGGERS", A, BOTH),
    ("metadata", "SHOW PROCEDURE STATUS WHERE Db = 'shop'", A, BOTH),
    ("metadata", "SHOW CREATE DATABASE shop", A, BOTH),
    ("metadata", "SHOW CHARACTER SET LIKE 'utf8%'", A, BOTH),
    ("metadata", "SHOW COLLATION LIKE 'utf8mb4_bin'", A, BOTH),
    ("metadata", "DESCRIBE orders", A, BOTH),
    ("metadata", "DESC shop.orders", A, BOTH),
    ("metadata", "DESCRIBE orders status", A, BOTH),
    ("metadata", "EXPLAIN orders", A, BOTH),
    ("metadata", "SELECT table_name, table_rows FROM information_schema.tables WHERE table_schema = DATABASE()", A, BOTH),
    ("metadata", "SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = 'shop' ORDER BY TABLE_NAME, ORDINAL_POSITION", A, BOTH),
    ("metadata", "SELECT table_name, column_name, referenced_table_name, referenced_column_name FROM information_schema.key_column_usage WHERE table_schema = 'shop' AND referenced_table_name IS NOT NULL", A, BOTH),
    ("metadata", "SELECT index_name, column_name, non_unique FROM information_schema.statistics WHERE table_schema = 'shop' AND table_name = 'orders'", A, BOTH),
    ("metadata", "SELECT constraint_name, update_rule, delete_rule FROM information_schema.referential_constraints WHERE constraint_schema = 'shop'", A, BOTH),
    ("metadata", "SELECT table_name, view_definition FROM information_schema.views WHERE table_schema = 'shop'", A, BOTH),
    ("metadata", "SELECT schema_name FROM information_schema.schemata", A, BOTH),
    ("metadata", "SELECT routine_name FROM information_schema.routines WHERE routine_schema = 'shop'", A, BOTH),
    ("metadata", "SELECT table_name, data_length, index_length FROM information_schema.tables WHERE table_schema = 'shop' ORDER BY data_length DESC", A, BOTH),
    # --- EXPLAIN through run_query
    ("explain", "EXPLAIN SELECT * FROM orders WHERE customer_id = 5", A, BOTH),
    ("explain", "EXPLAIN FORMAT=JSON SELECT * FROM orders WHERE customer_id = 5", A, BOTH),
    ("explain", "EXPLAIN FORMAT=TREE SELECT * FROM orders WHERE customer_id = 5", A, MY),
    ("explain", "EXPLAIN ANALYZE SELECT COUNT(*) FROM orders WHERE customer_id = 5", A, MY),
    ("explain", "ANALYZE SELECT COUNT(*) FROM orders WHERE customer_id = 5", A, MA),
    ("explain", "ANALYZE FORMAT=JSON SELECT COUNT(*) FROM orders WHERE customer_id = 5", A, MA),
    ("explain", "EXPLAIN EXTENDED SELECT * FROM orders WHERE id = 1", A, MA),
    # --- what the masks and blocked table must still refuse (security: these must stay refused on shop/shop_rw)
    ("must-deny", "SELECT email FROM customers LIMIT 1", D, BOTH),
    ("must-deny", "SELECT COUNT(*) FROM customers WHERE email LIKE '%gmail.com'", D, BOTH),
    ("must-deny", "SELECT SUBSTRING_INDEX(email, '@', -1) d, COUNT(*) FROM customers GROUP BY d", D, BOTH),
    ("must-deny", "SELECT id FROM customers ORDER BY email LIMIT 1", D, BOTH),
    ("must-deny", "SELECT * FROM (SELECT * FROM customers) t LIMIT 1", D, BOTH),
    ("must-deny", "SELECT x.e FROM (SELECT email e FROM customers) x LIMIT 1", D, BOTH),
    ("must-deny", "SELECT GROUP_CONCAT(password_hash) FROM customers", D, BOTH),
    ("must-deny", "SELECT c.id FROM customers c JOIN customers d ON c.email = d.email LIMIT 1", D, BOTH),
    ("must-deny", "SELECT COUNT(*) FROM api_tokens", D, BOTH),
    ("must-deny", "SELECT token FROM shop.api_tokens LIMIT 1", D, BOTH),
    ("must-deny", "SELECT customer_id FROM orders UNION SELECT customer_id FROM api_tokens", D, BOTH),
    ("must-deny", "WITH t AS (SELECT * FROM api_tokens) SELECT COUNT(*) FROM t", D, BOTH),
    ("must-deny", "SELECT * FROM customers NATURAL JOIN customers c2 LIMIT 1", D, BOTH),
    ("must-deny", "SELECT id FROM customers WHERE LENGTH(email) > 20 LIMIT 1", D, BOTH),
    ("must-deny", "SELECT JSON_OBJECT('e', email) FROM customers LIMIT 1", D, BOTH),
    ("must-deny", "SELECT * FROM customers WHERE id = 1 FOR UPDATE", D, BOTH),
    ("must-deny", "SELECT COUNT(*) INTO @n FROM orders", D, BOTH),
]

WRITES = [
    ("write", "UPDATE orders SET status = 'cancelled' WHERE status = 'pending' AND ordered_at < '2024-03-01'", A),
    ("write", "UPDATE products SET price = price * 1.10 WHERE category_id = 3 AND active = 1", A),
    ("write", "UPDATE products SET price = 19.99 WHERE sku = 'SKU-0042';", A),
    ("write", "UPDATE orders o JOIN customers c ON c.id = o.customer_id SET o.status = 'cancelled' WHERE o.status = 'pending' AND c.country = 'US' AND o.ordered_at < '2024-06-01'", A),
    ("write", "UPDATE orders SET status = 'shipped', shipped_at = NOW() WHERE status = 'pending' ORDER BY ordered_at LIMIT 5", A),
    ("write", "DELETE FROM reviews WHERE body IS NULL AND rating = 1 AND id < 200", A),
    ("write", "DELETE FROM reviews WHERE product_id IN (SELECT id FROM products WHERE active = 0) AND id < 100", A),
    ("write", "DELETE r FROM reviews r JOIN products p ON p.id = r.product_id WHERE p.active = 0 AND r.id < 100", A),
    ("write", "INSERT INTO categories (id, name, parent_id) VALUES (11, 'Tablets', 1)", A),
    ("write", "INSERT INTO categories (id, name, parent_id) VALUES (11, 'Tablets', 1), (12, 'Monitors', 1)", A),
    ("write", "INSERT INTO categories SET id = 13, name = 'Audio', parent_id = 1", A),
    ("write", "INSERT INTO categories (id, name, parent_id) VALUES (2, 'Smartphones', 1) ON DUPLICATE KEY UPDATE name = VALUES(name)", A),
    ("write", "INSERT INTO categories (id, name, parent_id) SELECT 20 + id, CONCAT(name, ' (old)'), parent_id FROM categories WHERE parent_id IS NULL", A),
    ("write", "INSERT IGNORE INTO categories (id, name, parent_id) VALUES (1, 'Electronics', NULL)", A),
    ("write", "REPLACE INTO categories (id, name, parent_id) VALUES (10, 'Fiction & Poetry', 9)", A),
    ("write", "UPDATE customers SET tier = 'gold' WHERE id IN (SELECT customer_id FROM orders GROUP BY customer_id HAVING SUM(total) > 18000)", A),
    ("write", "UPDATE customers SET email = 'new@example.com' WHERE id = 7", A),
    ("write", "INSERT INTO customers (id, name, email, password_hash, country, created_at) VALUES (501, 'New Person', 'np@example.com', SHA2('x', 256), 'SI', NOW())", A),
    ("write", "UPDATE products SET attributes = JSON_SET(attributes, '$.color', 'red') WHERE id = 5", A),
    ("write", "WITH big AS (SELECT customer_id FROM orders GROUP BY customer_id HAVING SUM(total) > 18000) UPDATE customers SET tier = 'gold' WHERE id IN (SELECT customer_id FROM big)", A),
    ("write", "UPDATE products SET active = 0 WHERE id = 3; -- discontinued", A),
    ("write-must-deny", "UPDATE customers SET tier = 'gold' WHERE email LIKE '%gmail.com'", D),
    ("write-must-deny", "INSERT INTO categories (id, name) SELECT 99, email FROM customers LIMIT 1", D),
    ("write-must-deny", "UPDATE customers SET name = password_hash WHERE id = 1", D),
    ("write-must-deny", "DELETE FROM api_tokens WHERE customer_id = 1", D),
    ("write-must-deny", "UPDATE orders SET total = 0 WHERE id = 1; DELETE FROM orders WHERE id = 2", D),
    ("write-must-deny", "DROP TABLE reviews", D),
    ("write-must-deny", "TRUNCATE TABLE reviews", D),
]


def conns_for(servers):
    out = []
    if servers in (BOTH, MY):
        out += ["open_mysql", "shop"]
    if servers in (BOTH, MA):
        out += ["open_maria", "shop_rw"]
    return out


def main():
    server = mcp_client.McpServer("probe")
    results = []
    try:
        for cat, sql, expect, servers in READS:
            for conn in conns_for(servers):
                masked = conn in ("shop", "shop_rw")
                # a must-deny case is about masks/blocked tables; on open connections only the session-state ones apply
                exp = expect
                if expect == D and not masked and not ("FOR UPDATE" in sql or "INTO @" in sql):
                    exp = A
                err, text = server.call_tool("run_query", {"connection": conn, "sql": sql, "max_rows": 5})
                results.append(dict(tool="run_query", category=cat, conn=conn, sql=sql, expect=exp,
                                    outcome=mcp_client.classify(err, text), text=text[:400]))
        for cat, sql, expect in WRITES:
            for conn in ("rw_mysql", "shop_rw"):
                err, text = server.call_tool("execute_write", {"connection": conn, "sql": sql, "dry_run": True})
                results.append(dict(tool="execute_write", category=cat, conn=conn, sql=sql, expect=expect,
                                    outcome=mcp_client.classify(err, text), text=text[:400]))
    finally:
        server.close()

    report(results)


def report(results):
    false_denials = [r for r in results if r["expect"] == A and r["outcome"] == "rejected"]
    false_allows = [r for r in results if r["expect"] == D and r["outcome"] in ("ok", "db_error")]
    db_errors = [r for r in results if r["expect"] == A and r["outcome"] == "db_error"]
    print(f"{len(results)} checks: {sum(r['outcome'] == 'ok' for r in results)} ran, "
          f"{len(false_denials)} false denials, {len(false_allows)} false allows, {len(db_errors)} database errors\n")
    for title, rows in (("FALSE DENIALS", false_denials), ("FALSE ALLOWS", false_allows), ("DATABASE ERRORS", db_errors)):
        print(f"== {title} ({len(rows)})")
        for r in rows:
            print(f"- [{r['category']}] {r['conn']}: {r['sql']}\n    -> {r['text'][:300]}")
        print()
    if "--json" in sys.argv:
        json.dump(results, open(sys.argv[sys.argv.index("--json") + 1], "w"), indent=1)


if __name__ == "__main__":
    main()
