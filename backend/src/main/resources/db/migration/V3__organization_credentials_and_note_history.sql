CREATE TABLE organization_guard (id INT PRIMARY KEY);
INSERT INTO organization_guard(id) VALUES (1);

CREATE TABLE department (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    code VARCHAR(32) NOT NULL UNIQUE,
    name VARCHAR(100) NOT NULL,
    parent_id BIGINT,
    version BIGINT NOT NULL DEFAULT 0,
    FOREIGN KEY (parent_id) REFERENCES department(id)
);
ALTER TABLE app_user ADD COLUMN department_id BIGINT;
ALTER TABLE app_user ADD COLUMN profile_version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE app_user ADD COLUMN must_change_password BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE app_user ADD CONSTRAINT fk_user_department FOREIGN KEY (department_id) REFERENCES department(id);

CREATE TABLE password_history (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY (user_id) REFERENCES app_user(id)
);
INSERT INTO password_history(user_id,password_hash) SELECT id,password_hash FROM app_user;

CREATE TABLE note_revision (
    note_id BIGINT NOT NULL,
    version BIGINT NOT NULL,
    title VARCHAR(200) NOT NULL,
    content LONGTEXT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (note_id,version),
    FOREIGN KEY (note_id) REFERENCES personal_note(id)
);
INSERT INTO note_revision(note_id,version,title,content) SELECT id,version,title,content FROM personal_note;
