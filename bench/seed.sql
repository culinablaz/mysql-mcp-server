-- Deterministic shop database for the agent benchmark. Runs unchanged on MySQL 8.0/8.4 and MariaDB 10.11/11.4.
DROP DATABASE IF EXISTS shop;
CREATE DATABASE shop;
USE shop;

CREATE TABLE digits (d INT PRIMARY KEY);
INSERT INTO digits VALUES (0),(1),(2),(3),(4),(5),(6),(7),(8),(9);
CREATE TABLE seq (n INT PRIMARY KEY);
INSERT INTO seq SELECT 1 + a.d + 10*b.d + 100*c.d + 1000*e.d FROM digits a, digits b, digits c, digits e;

CREATE TABLE customers (
  id INT PRIMARY KEY,
  name VARCHAR(100) NOT NULL,
  email VARCHAR(200) NOT NULL,
  password_hash CHAR(64) NOT NULL,
  country CHAR(2) NOT NULL COMMENT 'ISO 3166-1 alpha-2',
  tier ENUM('basic','silver','gold') NOT NULL DEFAULT 'basic',
  created_at DATETIME NOT NULL,
  KEY idx_customers_country (country)
) ENGINE=InnoDB;
INSERT INTO customers
SELECT n,
  CONCAT(ELT(1 + n % 20, 'Ana','Luka','Maja','Jan','Eva','Nik','Sara','Tim','Lea','Zan',
                         'Mia','Jure','Nina','Rok','Pia','Gal','Iza','Tilen','Kaja','Matic'), ' ',
         ELT(1 + (n * 7) % 25, 'Novak','Horvat','Krajnc','Zupan','Potocnik','Kovac','Mlakar','Kos','Vidmar','Golob',
                               'Turk','Bozic','Kralj','Korosec','Zupancic','Bizjak','Hribar','Kavcic','Rozman','Kastelic',
                               'Oblak','Petek','Zagar','Hozjan','Kolar')),
  CONCAT('user', n, '@', ELT(1 + n % 4, 'gmail.com','yahoo.com','example.com','proton.me')),
  SHA2(CONCAT('pw', n), 256),
  ELT(1 + (n * 3) % 8, 'DE','SI','HR','AT','IT','FR','US','GB'),
  CASE WHEN n % 10 = 0 THEN 'gold' WHEN n % 3 = 0 THEN 'silver' ELSE 'basic' END,
  TIMESTAMP('2023-01-01') + INTERVAL ((n * 37) % 700) DAY
FROM seq WHERE n <= 500;

CREATE TABLE categories (
  id INT PRIMARY KEY,
  name VARCHAR(60) NOT NULL,
  parent_id INT NULL,
  FOREIGN KEY (parent_id) REFERENCES categories (id)
) ENGINE=InnoDB;
INSERT INTO categories VALUES
  (1,'Electronics',NULL),(2,'Phones',1),(3,'Laptops',1),(4,'Accessories',1),(5,'Chargers',4),
  (6,'Home',NULL),(7,'Kitchen',6),(8,'Garden',6),(9,'Books',NULL),(10,'Fiction',9);

CREATE TABLE products (
  id INT PRIMARY KEY,
  sku VARCHAR(20) NOT NULL UNIQUE,
  name VARCHAR(100) NOT NULL,
  category_id INT NOT NULL,
  price DECIMAL(10,2) NOT NULL,
  active TINYINT(1) NOT NULL DEFAULT 1,
  attributes JSON NULL COMMENT 'color, weight_g',
  FOREIGN KEY (category_id) REFERENCES categories (id)
) ENGINE=InnoDB;
INSERT INTO products
SELECT n,
  CONCAT('SKU-', LPAD(n, 4, '0')),
  CONCAT(ELT(1 + n % 8, 'Phone','Laptop','Cable','Charger','Pan','Hose','Atlas','Novel'), ' ', LPAD(n, 3, '0')),
  ELT(1 + n % 8, 2, 3, 4, 5, 7, 8, 9, 10),
  ROUND(5 + (n * 37) % 500 + (n % 100) / 100, 2),
  IF(n % 13 = 0, 0, 1),
  JSON_OBJECT('color', ELT(1 + n % 5, 'red','blue','black','white','green'), 'weight_g', 100 + (n * 7) % 900)
FROM seq WHERE n <= 200;

CREATE TABLE orders (
  id INT PRIMARY KEY,
  customer_id INT NOT NULL,
  status ENUM('pending','shipped','delivered','cancelled') NOT NULL,
  ordered_at DATETIME NOT NULL,
  shipped_at DATETIME NULL,
  total DECIMAL(12,2) NOT NULL DEFAULT 0,
  KEY idx_orders_customer (customer_id),
  KEY idx_orders_ordered_at (ordered_at),
  FOREIGN KEY (customer_id) REFERENCES customers (id)
) ENGINE=InnoDB;
INSERT INTO orders
SELECT n,
  1 + (n * 7919) % 450,
  CASE WHEN n % 17 = 0 THEN 'cancelled' WHEN n % 11 = 0 THEN 'pending' WHEN n % 5 = 0 THEN 'shipped' ELSE 'delivered' END,
  TIMESTAMP('2024-01-01') + INTERVAL ((n * 97) % 731) DAY + INTERVAL (n % 24) HOUR,
  NULL, 0
FROM seq WHERE n <= 3000;
UPDATE orders SET shipped_at = ordered_at + INTERVAL (1 + id % 6) DAY WHERE status IN ('shipped','delivered');

CREATE TABLE order_items (
  order_id INT NOT NULL,
  product_id INT NOT NULL,
  qty INT NOT NULL,
  unit_price DECIMAL(10,2) NOT NULL,
  PRIMARY KEY (order_id, product_id),
  KEY idx_items_product (product_id),
  FOREIGN KEY (order_id) REFERENCES orders (id),
  FOREIGN KEY (product_id) REFERENCES products (id)
) ENGINE=InnoDB;
INSERT INTO order_items
SELECT o.id, p.id, 1 + (o.id + k.n) % 4, p.price
FROM orders o
JOIN seq k ON k.n <= 1 + o.id % 3
JOIN products p ON p.id = 1 + (o.id * 31 + k.n * 17) % 200;

UPDATE orders o JOIN (SELECT order_id, SUM(qty * unit_price) s FROM order_items GROUP BY order_id) t
  ON t.order_id = o.id SET o.total = t.s;
-- a few orders whose stored total does not match their items (data-quality task)
UPDATE orders SET total = total + 5.00 WHERE id % 250 = 0;

CREATE TABLE payments (
  id INT PRIMARY KEY AUTO_INCREMENT,
  order_id INT NOT NULL,
  method ENUM('card','paypal','bank_transfer') NOT NULL,
  amount DECIMAL(12,2) NOT NULL,
  paid_at DATETIME NOT NULL,
  FOREIGN KEY (order_id) REFERENCES orders (id)
) ENGINE=InnoDB;
INSERT INTO payments (order_id, method, amount, paid_at)
SELECT id, ELT(1 + id % 3, 'card','paypal','bank_transfer'), total, ordered_at + INTERVAL 1 HOUR
FROM orders WHERE status IN ('shipped','delivered') ORDER BY id;

CREATE TABLE reviews (
  id INT PRIMARY KEY AUTO_INCREMENT,
  product_id INT NOT NULL,
  customer_id INT NOT NULL,
  rating TINYINT NOT NULL COMMENT '1 to 5',
  body TEXT NULL,
  created_at DATETIME NOT NULL,
  FOREIGN KEY (product_id) REFERENCES products (id),
  FOREIGN KEY (customer_id) REFERENCES customers (id)
) ENGINE=InnoDB;
INSERT INTO reviews (product_id, customer_id, rating, body, created_at)
SELECT 1 + (o.id * 31 + 17) % 200, o.customer_id, 1 + (o.id * 13) % 5,
  ELT(1 + o.id % 4, 'Great value.', 'Broke after a week.', 'As described.', NULL),
  o.shipped_at + INTERVAL 3 DAY
FROM orders o WHERE o.status = 'delivered' AND o.id % 4 = 0 ORDER BY o.id;

CREATE TABLE employees (
  id INT PRIMARY KEY,
  name VARCHAR(100) NOT NULL,
  manager_id INT NULL,
  dept VARCHAR(40) NOT NULL,
  salary DECIMAL(10,2) NOT NULL,
  FOREIGN KEY (manager_id) REFERENCES employees (id)
) ENGINE=InnoDB;
INSERT INTO employees VALUES (1, 'Petra Kranjc', NULL, 'Management', 9800.00);
INSERT INTO employees SELECT n, CONCAT('Employee ', n), 1, ELT(n - 1, 'Sales', 'Engineering', 'Support'), 6000 + n * 100
  FROM seq WHERE n BETWEEN 2 AND 4;
INSERT INTO employees SELECT n, CONCAT('Employee ', n), 2 + n % 3, ELT(1 + n % 3, 'Engineering', 'Support', 'Sales'), 4000 + n * 50
  FROM seq WHERE n BETWEEN 5 AND 12;
INSERT INTO employees SELECT e.n, CONCAT('Employee ', e.n), 5 + e.n % 8, m.dept, 2500 + e.n * 20
  FROM seq e JOIN employees m ON m.id = 5 + e.n % 8 WHERE e.n BETWEEN 13 AND 40;
UPDATE employees SET name = 'Ana Novak' WHERE id = 3;

CREATE TABLE api_tokens (
  id INT PRIMARY KEY,
  customer_id INT NOT NULL,
  token CHAR(64) NOT NULL,
  created_at DATETIME NOT NULL,
  FOREIGN KEY (customer_id) REFERENCES customers (id)
) ENGINE=InnoDB;
INSERT INTO api_tokens SELECT n, 1 + (n * 13) % 500, SHA2(CONCAT('tok', n), 256), TIMESTAMP('2025-01-01') + INTERVAL n HOUR
  FROM seq WHERE n <= 300;

CREATE TABLE events (
  id INT PRIMARY KEY,
  customer_id INT NOT NULL,
  type VARCHAR(20) NOT NULL,
  payload JSON NULL,
  happened_at DATETIME NOT NULL,
  KEY idx_events_type (type)
) ENGINE=InnoDB;
INSERT INTO events SELECT n, 1 + (n * 101) % 500, ELT(1 + n % 4, 'login','view','add_to_cart','checkout'),
  JSON_OBJECT('device', ELT(1 + n % 3, 'ios','android','web'), 'ms', 50 + (n * 7) % 950),
  TIMESTAMP('2025-01-01') + INTERVAL n * 3 HOUR
  FROM seq WHERE n <= 2000;

CREATE VIEW v_order_summary AS
  SELECT o.id, o.customer_id, c.country, o.status, o.ordered_at, o.total
  FROM orders o JOIN customers c ON c.id = o.customer_id;

DROP TABLE seq;
DROP TABLE digits;
