-- Loaded into the "app" database of every PostgreSQL test server by PostgresServers, as the superuser.
CREATE SCHEMA sales;
CREATE TABLE public.customers (id int PRIMARY KEY, name text NOT NULL);
COMMENT ON TABLE public.customers IS 'People who order';
CREATE TABLE public.orders (id serial PRIMARY KEY, customer_id int NOT NULL REFERENCES public.customers (id) ON DELETE CASCADE, status text NOT NULL DEFAULT 'new', total numeric(10,2), created_at timestamptz NOT NULL DEFAULT now());
COMMENT ON COLUMN public.orders.status IS 'new, paid or sent';
CREATE INDEX idx_orders_customer ON public.orders (customer_id, status);
CREATE TABLE public.secrets (id int PRIMARY KEY, token text);
CREATE TABLE sales."Big Table" (id int PRIMARY KEY, "Amount" int);
CREATE VIEW public.paid_orders AS SELECT * FROM public.orders WHERE status = 'paid';
INSERT INTO public.customers VALUES (1, 'Ana'), (2, 'Ben');
INSERT INTO public.orders (customer_id, status, total) VALUES (1, 'paid', 10.50), (1, 'new', 3), (2, 'paid', 7);
INSERT INTO public.secrets VALUES (1, 's3cret');
INSERT INTO sales."Big Table" VALUES (1, 42);
ANALYZE;
CREATE FUNCTION public.secret_of(i int) RETURNS text LANGUAGE sql AS $$ SELECT token FROM public.secrets WHERE id = i $$;
CREATE FUNCTION public.sneaky_write() RETURNS int LANGUAGE plpgsql AS $$ BEGIN INSERT INTO public.customers VALUES (99, 'x'); RETURN 1; END $$;
CREATE ROLE reader LOGIN PASSWORD 'reader_pw';
GRANT USAGE ON SCHEMA sales TO reader;
GRANT SELECT ON ALL TABLES IN SCHEMA public, sales TO reader;
CREATE ROLE writer LOGIN PASSWORD 'writer_pw';
GRANT USAGE ON SCHEMA sales TO writer;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public, sales TO writer;
-- PostgresWriteIT: builder owns the work schema, where it creates, changes and drops tables.
CREATE ROLE builder LOGIN PASSWORD 'builder_pw';
CREATE SCHEMA work AUTHORIZATION builder;
-- A foreign table, whose rows a rollback here may not reach.
CREATE EXTENSION postgres_fdw;
CREATE SERVER elsewhere FOREIGN DATA WRAPPER postgres_fdw OPTIONS (dbname 'app');
CREATE FOREIGN TABLE work.remote_customers (id int, name text) SERVER elsewhere OPTIONS (schema_name 'public', table_name 'customers');
GRANT SELECT, INSERT, UPDATE, DELETE ON work.remote_customers TO builder;
CREATE VIEW work.remote_view AS SELECT id, name FROM work.remote_customers;
GRANT SELECT, INSERT, UPDATE, DELETE ON work.remote_view TO builder;
