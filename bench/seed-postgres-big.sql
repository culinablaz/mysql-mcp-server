-- page_views of seed-big.sql for PostgreSQL: the same 20M rows and indexes, about 2 GB. Load after seed-postgres.sql.
SET client_min_messages = warning;
SET maintenance_work_mem = '512MB';
DROP TABLE IF EXISTS page_views;
CREATE TABLE page_views (
  id bigint NOT NULL,
  customer_id int NOT NULL,
  url varchar(100) NOT NULL,
  viewed_at timestamp NOT NULL,
  duration_ms int NOT NULL,
  referrer varchar(200)
);
INSERT INTO page_views
SELECT x + 1, 1 + (x * 7919) % 500,
  CASE (x * 13) % 12 WHEN 0 THEN '/' WHEN 1 THEN '/search' WHEN 2 THEN '/cart' WHEN 3 THEN '/checkout'
    WHEN 4 THEN '/account' WHEN 5 THEN '/help' WHEN 6 THEN '/product/' || 1 + x % 200
    WHEN 7 THEN '/category/' || 1 + x % 10 WHEN 8 THEN '/blog' WHEN 9 THEN '/login' WHEN 10 THEN '/signup'
    ELSE '/orders' END,
  timestamp '2024-01-01' + x * interval '3 seconds',
  20 + (x * 37) % 30000,
  CASE WHEN x % 3 <> 0 THEN 'https://ref' || x % 97 || '.example.com/campaign/' || x % 1000 END
FROM generate_series(0::bigint, 19999999) x;
ALTER TABLE page_views ADD PRIMARY KEY (id);
CREATE INDEX idx_pv_customer ON page_views (customer_id);
CREATE INDEX idx_pv_viewed_at ON page_views (viewed_at);
VACUUM ANALYZE page_views;
