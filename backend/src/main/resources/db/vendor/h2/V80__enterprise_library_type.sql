ALTER TABLE knowledge_library ADD COLUMN enterprise_visible BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE knowledge_library DROP CONSTRAINT ck_library_type_department;
ALTER TABLE knowledge_library ADD CONSTRAINT ck_library_type_scope CHECK (
    (library_type = 'DEPARTMENT' AND department_id IS NOT NULL AND enterprise_visible = FALSE)
    OR (library_type IN ('LEGACY','PERSONAL') AND department_id IS NULL AND enterprise_visible = FALSE)
    OR (library_type = 'ENTERPRISE' AND department_id IS NULL)
);
