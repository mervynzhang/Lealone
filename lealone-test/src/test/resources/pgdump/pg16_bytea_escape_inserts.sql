--
-- PostgreSQL database dump
--

\restrict OUswmawKhHz9We23UGrSberhytMeUC7W7NfiHOFhVAAETFTaV613tnea8HgYHDd

-- Dumped from database version 16.15 (Debian 16.15-1.pgdg13+2)
-- Dumped by pg_dump version 16.15 (Debian 16.15-1.pgdg13+2)

SET statement_timeout = 0;
SET lock_timeout = 0;
SET idle_in_transaction_session_timeout = 0;
SET client_encoding = 'UTF8';
SET standard_conforming_strings = on;
SELECT pg_catalog.set_config('search_path', '', false);
SET check_function_bodies = false;
SET xmloption = content;
SET client_min_messages = warning;
SET row_security = off;

--
-- Name: app; Type: SCHEMA; Schema: -; Owner: postgres
--

CREATE SCHEMA app;


ALTER SCHEMA app OWNER TO postgres;

SET default_tablespace = '';

SET default_table_access_method = heap;

--
-- Name: bytea_cases; Type: TABLE; Schema: app; Owner: postgres
--

CREATE TABLE app.bytea_cases (
    id integer NOT NULL,
    b bytea
);


ALTER TABLE app.bytea_cases OWNER TO postgres;

--
-- Data for Name: bytea_cases; Type: TABLE DATA; Schema: app; Owner: postgres
--

INSERT INTO app.bytea_cases VALUES (1, 'abc');
INSERT INTO app.bytea_cases VALUES (2, 'deadbeef');
INSERT INTO app.bytea_cases VALUES (3, '\000\377\020');
INSERT INTO app.bytea_cases VALUES (4, '\\x');
INSERT INTO app.bytea_cases VALUES (5, 'abc\\def');
INSERT INTO app.bytea_cases VALUES (6, '');
INSERT INTO app.bytea_cases VALUES (7, 'hello world');
INSERT INTO app.bytea_cases VALUES (8, '\000');
INSERT INTO app.bytea_cases VALUES (9, '0123456789ABCDEF');
INSERT INTO app.bytea_cases VALUES (10, 'null');


--
-- Name: bytea_cases bytea_cases_pkey; Type: CONSTRAINT; Schema: app; Owner: postgres
--

ALTER TABLE ONLY app.bytea_cases
    ADD CONSTRAINT bytea_cases_pkey PRIMARY KEY (id);


--
-- PostgreSQL database dump complete
--

\unrestrict OUswmawKhHz9We23UGrSberhytMeUC7W7NfiHOFhVAAETFTaV613tnea8HgYHDd

