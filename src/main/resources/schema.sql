CREATE TABLE IF NOT EXISTS rooms (
  id VARCHAR(36) PRIMARY KEY,
  title VARCHAR(100) NOT NULL,
  version BIGINT NOT NULL,
  revision BIGINT NOT NULL,
  status VARCHAR(16) NOT NULL,
  next_role VARCHAR(16),
  remaining INT NOT NULL,
  record_text TEXT,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS messages (
  room_id VARCHAR(36) NOT NULL,
  seq BIGINT NOT NULL,
  author VARCHAR(16) NOT NULL,
  body TEXT NOT NULL,
  request_id VARCHAR(36),
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (room_id, seq),
  UNIQUE (room_id, request_id),
  FOREIGN KEY (room_id) REFERENCES rooms(id)
);
