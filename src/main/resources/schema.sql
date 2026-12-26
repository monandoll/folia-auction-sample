CREATE TABLE IF NOT EXISTS accounts (
  player_uuid BINARY(16) NOT NULL PRIMARY KEY,
  balance     BIGINT NOT NULL CHECK (balance >= 0)
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS listings (
  id          BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  seller_uuid BINARY(16) NOT NULL,
  buyer_uuid  BINARY(16) NULL,
  item_data   MEDIUMBLOB NOT NULL,
  price       BIGINT NOT NULL CHECK (price > 0),
  status      ENUM('PREPARING', 'ACTIVE', 'SOLD', 'CANCELLED', 'EXPIRED') NOT NULL,
  created_at  DATETIME(3) NOT NULL,
  expires_at  DATETIME(3) NOT NULL,
  INDEX idx_listings_status (status, expires_at),
  INDEX idx_listings_seller (seller_uuid, status)
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS ledger (
  id          BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  listing_id  BIGINT NULL,
  player_uuid BINARY(16) NOT NULL,
  amount      BIGINT NOT NULL,
  reason      VARCHAR(16) NOT NULL,
  created_at  DATETIME(3) NOT NULL,
  UNIQUE KEY uq_ledger_listing_reason (listing_id, reason),
  INDEX idx_ledger_player (player_uuid, id),
  CONSTRAINT fk_ledger_listing FOREIGN KEY (listing_id) REFERENCES listings (id)
) ENGINE = InnoDB;

CREATE TABLE IF NOT EXISTS deliveries (
  id           BINARY(16) NOT NULL PRIMARY KEY,
  listing_id   BIGINT NOT NULL,
  player_uuid  BINARY(16) NOT NULL,
  item_data    MEDIUMBLOB NOT NULL,
  status       ENUM('PENDING', 'DELIVERED') NOT NULL,
  created_at   DATETIME(3) NOT NULL,
  delivered_at DATETIME(3) NULL,
  UNIQUE KEY uq_deliveries_listing (listing_id),
  INDEX idx_deliveries_player (player_uuid, status),
  CONSTRAINT fk_deliveries_listing FOREIGN KEY (listing_id) REFERENCES listings (id)
) ENGINE = InnoDB;
