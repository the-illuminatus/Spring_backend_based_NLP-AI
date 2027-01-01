-- RAG-2 knowledge store, script 1 of 2: database, roles and the pgvector extension.
--
-- Run once with psql, as an administrator, on PostgreSQL 15 or later with pgvector installed. Use a server
-- or container set aside for this, never the operational QueryPilot database. Then run
-- V1__knowledge_embedding.sql as qp_rag_owner.
--
-- Passwords are psql variables; never write them into this file. Without them the script stops:
--   \set rag_owner_password '<choose a password>'
--   \set rag_app_password '<choose another password>'
--   \i 01-create-database-and-roles.sql

\set ON_ERROR_STOP on

-- Owns the table and runs the versioned scripts. The application never uses it.
CREATE ROLE qp_rag_owner LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD :'rag_owner_password';

-- Used by the application.
CREATE ROLE qp_rag_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD :'rag_app_password';

CREATE DATABASE querypilot_rag OWNER qp_rag_owner ENCODING 'UTF8' TEMPLATE template0;

-- By default every role may connect and create temporary tables.
REVOKE ALL ON DATABASE querypilot_rag FROM PUBLIC;
GRANT CONNECT ON DATABASE querypilot_rag TO qp_rag_app;

\connect querypilot_rag

CREATE EXTENSION vector;

REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO qp_rag_app;
