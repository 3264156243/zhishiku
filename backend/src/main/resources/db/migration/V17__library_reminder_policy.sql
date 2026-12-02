CREATE TABLE library_reminder_policy (
    library_id BIGINT PRIMARY KEY,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    advance_days INT NOT NULL DEFAULT 7,
    policy_version BIGINT NOT NULL DEFAULT 0,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY(library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE,
    CHECK(advance_days BETWEEN 0 AND 365),
    CHECK(policy_version >= 0)
);
-- Missing rows intentionally mean enabled/7 days/version 0. Reads do not create rows.
