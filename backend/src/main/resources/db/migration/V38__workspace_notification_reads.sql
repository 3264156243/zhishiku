CREATE TABLE workspace_notification_read (
 user_id BIGINT NOT NULL,
 notification_key VARCHAR(64) NOT NULL,
 read_at TIMESTAMP(6) NOT NULL,
 PRIMARY KEY (user_id, notification_key),
 FOREIGN KEY (user_id) REFERENCES app_user(id) ON DELETE CASCADE
);
