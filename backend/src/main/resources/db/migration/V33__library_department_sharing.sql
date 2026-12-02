CREATE TABLE library_department_grant (
 library_id BIGINT NOT NULL,
 department_id BIGINT NOT NULL,
 member_role VARCHAR(16) NOT NULL CHECK (member_role IN ('READER','EDITOR')),
 can_download BOOLEAN NOT NULL DEFAULT FALSE,
 PRIMARY KEY (library_id,department_id),
 FOREIGN KEY (library_id) REFERENCES knowledge_library(id) ON DELETE CASCADE,
 FOREIGN KEY (department_id) REFERENCES department(id),
 INDEX ix_department_grant_department_lib (department_id,library_id)
);
