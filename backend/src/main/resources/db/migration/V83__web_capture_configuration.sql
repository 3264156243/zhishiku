CREATE TABLE web_capture_configuration (
    id INT PRIMARY KEY,
    version BIGINT NOT NULL DEFAULT 0,
    enabled BOOLEAN NULL,
    allowed_hosts VARCHAR(12800) NULL,
    updated_by VARCHAR(80) NULL,
    updated_at TIMESTAMP(6) NULL,
    CONSTRAINT ck_web_capture_singleton CHECK (id=1)
);
INSERT INTO web_capture_configuration(id) VALUES (1);
