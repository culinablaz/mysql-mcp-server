-- Large table for the slow-query benchmark (MySQL). About 20M rows, ~2 GB. Load after seed.sql.
USE shop;
DROP TABLE IF EXISTS page_views;
CREATE TABLE digits (d INT PRIMARY KEY);
INSERT INTO digits VALUES (0),(1),(2),(3),(4),(5),(6),(7),(8),(9);
CREATE TABLE page_views (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  customer_id INT NOT NULL,
  url VARCHAR(100) NOT NULL,
  viewed_at DATETIME NOT NULL,
  duration_ms INT NOT NULL,
  referrer VARCHAR(200) NULL
) ENGINE=InnoDB;
SET @n := 0;
INSERT INTO page_views (customer_id, url, viewed_at, duration_ms, referrer)
SELECT 1 + (x * 7919) % 500,
  ELT(1 + (x * 13) % 12, '/', '/search', '/cart', '/checkout', '/account', '/help',
      CONCAT('/product/', 1 + x % 200), CONCAT('/category/', 1 + x % 10), '/blog', '/login', '/signup', '/orders'),
  TIMESTAMP('2024-01-01') + INTERVAL (x * 3) SECOND,
  20 + (x * 37) % 30000,
  IF(x % 3 = 0, NULL, CONCAT('https://ref', x % 97, '.example.com/campaign/', x % 1000))
FROM (SELECT a.d + 10*b.d + 100*c.d + 1000*e.d + 10000*f.d + 100000*g.d + 1000000*h.d + 10000000*k.d AS x
      FROM digits a, digits b, digits c, digits e, digits f, digits g, digits h, digits k
      WHERE k.d < 2) s;
DROP TABLE digits;
ALTER TABLE page_views ADD KEY idx_pv_customer (customer_id), ADD KEY idx_pv_viewed_at (viewed_at);
ANALYZE TABLE page_views;
