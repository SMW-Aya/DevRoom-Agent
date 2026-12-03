CREATE TABLE IF NOT EXISTS projects (
  id VARCHAR(36) PRIMARY KEY,
  name VARCHAR(100) NOT NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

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

CREATE TABLE IF NOT EXISTS review_drafts (
  id VARCHAR(36) PRIMARY KEY,
  room_id VARCHAR(36) NOT NULL,
  transcript_version BIGINT NOT NULL,
  edit_version BIGINT NOT NULL,
  original_items LONGTEXT NOT NULL,
  edited_items LONGTEXT NOT NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  confirmed_at TIMESTAMP,
  FOREIGN KEY (room_id) REFERENCES rooms(id)
);

CREATE TABLE IF NOT EXISTS review_records (
  id VARCHAR(36) PRIMARY KEY,
  draft_id VARCHAR(36) NOT NULL,
  item_index INT NOT NULL,
  kind VARCHAR(24) NOT NULL,
  item_text TEXT NOT NULL,
  source_refs TEXT NOT NULL,
  status VARCHAR(16) NOT NULL,
  superseded_by VARCHAR(36),
  updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (draft_id, item_index),
  FOREIGN KEY (draft_id) REFERENCES review_drafts(id),
  FOREIGN KEY (superseded_by) REFERENCES review_records(id)
);

CREATE TABLE IF NOT EXISTS assistant_conversations (
  id VARCHAR(36) PRIMARY KEY,
  project_id VARCHAR(36) NOT NULL,
  goal TEXT,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (project_id) REFERENCES projects(id)
);

CREATE TABLE IF NOT EXISTS assistant_turns (
  conversation_id VARCHAR(36) NOT NULL,
  seq BIGINT NOT NULL,
  request_id VARCHAR(36) NOT NULL,
  question_text TEXT NOT NULL,
  answer_json LONGTEXT NOT NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (conversation_id, seq),
  UNIQUE (conversation_id, request_id),
  FOREIGN KEY (conversation_id) REFERENCES assistant_conversations(id)
);
