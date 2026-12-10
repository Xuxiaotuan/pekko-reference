-- Grant required MySQL replication and snapshot privileges to the dedicated capture account
-- The restart admission check reads INNODB_TRX to prove earlier source transactions drained.
GRANT REPLICATION SLAVE, REPLICATION CLIENT, PROCESS ON *.* TO 'cdc_source'@'%';
GRANT SELECT, CREATE, INSERT, UPDATE ON shop.* TO 'cdc_source'@'%';
FLUSH PRIVILEGES;

USE shop;

CREATE TABLE IF NOT EXISTS orders (
  id BIGINT NOT NULL PRIMARY KEY,
  customer VARCHAR(64) NOT NULL,
  amount DECIMAL(12, 2) NOT NULL,
  status VARCHAR(32) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

INSERT INTO orders (id, customer, amount, status) VALUES
  (1001, 'alice', 129.50, 'PAID'),
  (1002, 'bob', 89.00, 'PENDING'),
  (1003, 'charlie', 340.00, 'SHIPPED');
