CREATE ROLE ragent_f18 LOGIN PASSWORD 'synthetic-f18-b-password';
CREATE DATABASE ragent_f18 OWNER ragent_f18;

\connect ragent_f18

CREATE EXTENSION IF NOT EXISTS vector;
ALTER SCHEMA public OWNER TO ragent_f18;
GRANT ALL ON SCHEMA public TO ragent_f18;
