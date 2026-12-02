ALTER TABLE knowledge_library
    ADD COLUMN department_id BIGINT,
    ADD CONSTRAINT fk_library_department FOREIGN KEY (department_id) REFERENCES department(id),
    DROP CHECK ck_library_type,
    ADD CONSTRAINT ck_library_type_department CHECK (
        (library_type = 'DEPARTMENT' AND department_id IS NOT NULL)
        OR (library_type IN ('LEGACY','PERSONAL') AND department_id IS NULL)
    );
