ALTER TABLE personal_note ADD COLUMN organization_version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE personal_note ADD CONSTRAINT uq_note_owner UNIQUE (id,owner_id);
CREATE TABLE personal_note_group (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 owner_id BIGINT NOT NULL,
 kind VARCHAR(16) NOT NULL,
 name VARCHAR(60) NOT NULL,
 name_key VARCHAR(60) NOT NULL,
 version BIGINT NOT NULL DEFAULT 0,
 FOREIGN KEY(owner_id) REFERENCES app_user(id) ON DELETE CASCADE,
 UNIQUE KEY uq_note_group_owner(id,owner_id),
 UNIQUE KEY uq_note_group_name(owner_id,kind,name_key)
);
CREATE TABLE personal_note_folder (
 note_id BIGINT PRIMARY KEY,
 owner_id BIGINT NOT NULL,
 folder_id BIGINT NOT NULL,
 FOREIGN KEY(note_id,owner_id) REFERENCES personal_note(id,owner_id) ON DELETE CASCADE,
 FOREIGN KEY(folder_id,owner_id) REFERENCES personal_note_group(id,owner_id) ON DELETE CASCADE
);
CREATE TABLE personal_note_tag (
 note_id BIGINT NOT NULL,
 owner_id BIGINT NOT NULL,
 tag_id BIGINT NOT NULL,
 PRIMARY KEY(note_id,tag_id),
 FOREIGN KEY(note_id,owner_id) REFERENCES personal_note(id,owner_id) ON DELETE CASCADE,
 FOREIGN KEY(tag_id,owner_id) REFERENCES personal_note_group(id,owner_id) ON DELETE CASCADE
);
-- Source IDs are immutable observations, deliberately not cascading with deleted conversations/libraries.
CREATE TABLE personal_note_origin (
 note_id BIGINT PRIMARY KEY,
 owner_id BIGINT NOT NULL,
 conversation_id BIGINT NOT NULL,
 turn_id BIGINT NOT NULL,
 library_id BIGINT NOT NULL,
 engine VARCHAR(40) NOT NULL,
 strategy VARCHAR(40) NOT NULL,
 evidence_json TEXT NOT NULL,
 generated_at TIMESTAMP(6) NOT NULL,
 saved_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY(note_id,owner_id) REFERENCES personal_note(id,owner_id) ON DELETE CASCADE,
 UNIQUE KEY uq_note_saved_turn(owner_id,turn_id)
);
