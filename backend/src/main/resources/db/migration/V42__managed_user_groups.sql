CREATE TABLE user_group (
 id BIGINT AUTO_INCREMENT PRIMARY KEY,
 name VARCHAR(100) NOT NULL UNIQUE,
 group_type VARCHAR(16) NOT NULL,
 rule_operator VARCHAR(3) NOT NULL,
 enabled BOOLEAN NOT NULL,
 version BIGINT NOT NULL DEFAULT 0,
 created_at TIMESTAMP(6) NOT NULL,
 updated_at TIMESTAMP(6) NOT NULL,
 CHECK (group_type IN ('STATIC','DYNAMIC')),
 CHECK (rule_operator IN ('AND','OR')),
 CHECK (version >= 0)
);
CREATE TABLE user_group_member (
 group_id BIGINT NOT NULL,
 user_id BIGINT NOT NULL,
 PRIMARY KEY(group_id,user_id),
 FOREIGN KEY(group_id) REFERENCES user_group(id) ON DELETE CASCADE,
 FOREIGN KEY(user_id) REFERENCES app_user(id) ON DELETE CASCADE,
 INDEX ix_user_group_member_user(user_id,group_id)
);
CREATE TABLE user_group_department (
 group_id BIGINT NOT NULL,
 department_id BIGINT NOT NULL,
 PRIMARY KEY(group_id,department_id),
 FOREIGN KEY(group_id) REFERENCES user_group(id) ON DELETE CASCADE,
 FOREIGN KEY(department_id) REFERENCES department(id),
 INDEX ix_user_group_department_rule(department_id,group_id)
);
CREATE TABLE user_group_account (
 group_id BIGINT NOT NULL,
 user_id BIGINT NOT NULL,
 PRIMARY KEY(group_id,user_id),
 FOREIGN KEY(group_id) REFERENCES user_group(id) ON DELETE CASCADE,
 FOREIGN KEY(user_id) REFERENCES app_user(id) ON DELETE CASCADE,
 INDEX ix_user_group_account_user(user_id,group_id)
);
CREATE TABLE library_group_grant (
 library_id BIGINT NOT NULL,
 group_id BIGINT NOT NULL,
 can_edit BOOLEAN NOT NULL,
 can_download BOOLEAN NOT NULL,
 PRIMARY KEY(library_id,group_id),
 FOREIGN KEY(library_id) REFERENCES knowledge_library(id),
 FOREIGN KEY(group_id) REFERENCES user_group(id),
 INDEX ix_library_group_grant_group(group_id,library_id)
);
