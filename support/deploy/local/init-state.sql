-- Provision dedicated SDK state account (strictly isolated from the control/target account `cdc_state`)
CREATE USER IF NOT EXISTS 'cdc_sdk_primary'@'%' IDENTIFIED BY 'sdk_local_pass';
GRANT ALL PRIVILEGES ON cdc_state.* TO 'cdc_sdk_primary'@'%';
GRANT ALL PRIVILEGES ON cdc_state.* TO 'cdc_state'@'%';
FLUSH PRIVILEGES;

USE cdc_state;

CREATE TABLE IF NOT EXISTS orders_mirror (
  id BIGINT NOT NULL PRIMARY KEY,
  customer VARCHAR(64) NOT NULL,
  amount DECIMAL(12, 2) NOT NULL,
  status VARCHAR(32) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
