-- H2 sizes VARCHAR by UTF-16 units. The application limits names to 100 Unicode code points.
ALTER TABLE knowledge_library ALTER COLUMN name VARCHAR(200) NOT NULL;
