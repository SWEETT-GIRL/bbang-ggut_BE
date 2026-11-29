-- Synthetic, disposable experiment only; these credentials are not service credentials.
CREATE ROLE dataops_migrator LOGIN PASSWORD 'v01-local-only';
CREATE ROLE dataops_worker LOGIN PASSWORD 'v01-local-only';
CREATE ROLE dataops_reader LOGIN PASSWORD 'v01-local-only';
CREATE ROLE dataops_writer LOGIN PASSWORD 'v01-local-only';
CREATE DATABASE dataops OWNER dataops_migrator;
CREATE DATABASE soboro;
COMMENT ON DATABASE dataops IS 'bbang-local-baseline-v01-disposable';
COMMENT ON DATABASE soboro IS 'bbang-local-baseline-v01-disposable';
REVOKE CONNECT ON DATABASE dataops, soboro FROM PUBLIC;
GRANT CONNECT ON DATABASE dataops TO dataops_migrator, dataops_worker;
GRANT CONNECT ON DATABASE soboro TO dataops_reader, dataops_writer;
\connect dataops
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO dataops_worker;
ALTER DEFAULT PRIVILEGES FOR ROLE dataops_migrator IN SCHEMA public
  GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO dataops_worker;
ALTER DEFAULT PRIVILEGES FOR ROLE dataops_migrator IN SCHEMA public
  GRANT USAGE, SELECT ON SEQUENCES TO dataops_worker;
\connect soboro
CREATE EXTENSION postgis;
-- Minimal serving schema contract for refresh, not a full production schema clone.
CREATE TABLE store (
  id bigint PRIMARY KEY, name text NOT NULL, address text, phone text, status text NOT NULL,
  naver_place_id text UNIQUE NOT NULL, instagram_handle text, category text,
  location geography(Point,4326), region_1st text, region_2nd text, region_3rd text,
  updated_at timestamp DEFAULT now()
);
CREATE TABLE menu_category(id bigint PRIMARY KEY, name text UNIQUE NOT NULL);
CREATE TABLE menu (
  id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, store_id bigint NOT NULL REFERENCES store(id),
  name text NOT NULL, normalized_name text, price integer, description varchar(255),
  deleted_at timestamp, like_count bigint DEFAULT 0, menu_category_id bigint REFERENCES menu_category(id),
  created_at timestamp DEFAULT now(), updated_at timestamp DEFAULT now(), created_by_member_id bigint
);
CREATE TABLE store_name_alias(id bigserial PRIMARY KEY, store_id bigint REFERENCES store(id), alias text, created_at timestamp DEFAULT now());
CREATE TABLE store_business_hour(id bigserial PRIMARY KEY, store_id bigint REFERENCES store(id), day_of_week text, open_time time, close_time time, is_closed boolean, UNIQUE(store_id,day_of_week));
CREATE TABLE contribution_report(id bigint PRIMARY KEY, report_type text, status text);
CREATE TABLE menu_contribution_report(id bigint PRIMARY KEY, contribution_report_id bigint, store_id bigint, menu_id bigint, name text, status text);
-- Independent committed-effect audit; used to detect repeated writes, not just final-value equality.
CREATE TABLE experiment_effect(id bigserial PRIMARY KEY, relation_name text, store_id bigint, operation text, before_row jsonb, after_row jsonb);
CREATE OR REPLACE FUNCTION experiment_audit() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER SET search_path=public,pg_temp AS $$
BEGIN
  IF TG_OP = 'INSERT' OR to_jsonb(OLD) IS DISTINCT FROM to_jsonb(NEW) THEN
    INSERT INTO experiment_effect(relation_name,store_id,operation,before_row,after_row)
      VALUES(TG_TABLE_NAME, (to_jsonb(NEW)->>CASE WHEN TG_TABLE_NAME='store' THEN 'id' ELSE 'store_id' END)::bigint,
        TG_OP, CASE WHEN TG_OP='INSERT' THEN NULL ELSE to_jsonb(OLD) END, to_jsonb(NEW));
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER experiment_store_audit AFTER UPDATE ON store FOR EACH ROW EXECUTE FUNCTION experiment_audit();
CREATE TRIGGER experiment_menu_audit AFTER INSERT OR UPDATE ON menu FOR EACH ROW EXECUTE FUNCTION experiment_audit();
GRANT USAGE ON SCHEMA public TO dataops_reader, dataops_writer;
GRANT SELECT ON store,menu,menu_category,store_name_alias,store_business_hour,contribution_report,menu_contribution_report TO dataops_reader;
GRANT SELECT ON store,menu,menu_category,store_name_alias,store_business_hour TO dataops_writer;
GRANT UPDATE(name,phone,instagram_handle,address,location,region_1st,region_2nd,region_3rd,updated_at) ON store TO dataops_writer;
GRANT INSERT,UPDATE(price,description,menu_category_id,deleted_at,updated_at) ON menu TO dataops_writer;
GRANT INSERT ON store_name_alias TO dataops_writer;
GRANT INSERT,DELETE,UPDATE(day_of_week) ON store_business_hour TO dataops_writer;
GRANT USAGE,SELECT ON SEQUENCE menu_id_seq,store_name_alias_id_seq,store_business_hour_id_seq TO dataops_writer;
