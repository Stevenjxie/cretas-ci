-- These tables predate the SmartBI versioned runner and are initialized by app
-- schema creation in deployed environments. The contract needs their RLS key;
-- the versioned DDL, including the learning candidates rename, is replayed below.
CREATE TABLE worker_trajectory (id bigserial PRIMARY KEY, factory_id text NOT NULL);
CREATE TABLE worker_daily_efficiency (id bigserial PRIMARY KEY, factory_id text NOT NULL);
CREATE TABLE worker_tracking_features (id bigserial PRIMARY KEY, factory_id text NOT NULL);
CREATE TABLE client_requirement_companies (id bigserial PRIMARY KEY, factory_id text NOT NULL);
CREATE TABLE efficiency_cost_records (id bigserial PRIMARY KEY, factory_id text NOT NULL);
CREATE TABLE camera_scene_understanding (id bigserial PRIMARY KEY, factory_id text NOT NULL);
CREATE TABLE camera_topology (id bigserial PRIMARY KEY, factory_id text NOT NULL);
CREATE TABLE scene_change_history (id bigserial PRIMARY KEY, factory_id text NOT NULL);
CREATE TABLE recording_analysis_tasks (id bigserial PRIMARY KEY, factory_id text NOT NULL);
CREATE TABLE smart_bi_shared_links (id bigserial PRIMARY KEY, factory_id text NOT NULL);
