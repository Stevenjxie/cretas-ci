-- Minimal disposable PostgreSQL fixture. It contains no production rows.
CREATE TABLE public.users (id bigint PRIMARY KEY, factory_id text NOT NULL, deleted_at timestamp);
INSERT INTO public.users VALUES (1765, 'LSMDEMO', NULL), (7777, 'F006', NULL);

CREATE TABLE public.cold_chain_equipment (id bigint PRIMARY KEY, factory_id text NOT NULL,
    equipment_code text NOT NULL, active boolean NOT NULL, deleted_at timestamp,
    target_temp_min numeric NOT NULL, target_temp_max numeric NOT NULL, tolerance_minutes int NOT NULL);
INSERT INTO public.cold_chain_equipment VALUES
    (2,'LSMDEMO','CC-LSM-01',true,NULL,0,4,15), (3,'LSMDEMO','CC-LSM-02',true,NULL,-25,-18,20),
    (4,'LSMDEMO','CC-LSM-03',true,NULL,0,4,15), (5,'F006','CC-LSM-03',true,NULL,0,4,60);

CREATE TABLE public.factory_equipment (id bigint PRIMARY KEY, factory_id text NOT NULL,
    status text NOT NULL, deleted_at timestamp);
INSERT INTO public.factory_equipment VALUES
    (922,'LSMDEMO','active',NULL),(923,'LSMDEMO','active',NULL),
    (924,'LSMDEMO','active',NULL),(925,'LSMDEMO','active',NULL),(926,'F006','active',NULL);

CREATE TABLE public.cold_chain_temp_readings (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    factory_id text NOT NULL, equipment_id bigint NOT NULL REFERENCES public.cold_chain_equipment(id),
    recorded_at timestamp NOT NULL, temperature numeric(5,2) NOT NULL,
    is_deviation boolean NOT NULL DEFAULT false, alert_sent boolean NOT NULL DEFAULT false, deleted_at timestamp,
    UNIQUE(factory_id, equipment_id, recorded_at));
INSERT INTO public.cold_chain_temp_readings (factory_id,equipment_id,recorded_at,temperature)
VALUES ('F006',5,TIMESTAMP '2026-06-01 00:05',3.10);

CREATE TABLE public.cold_chain_alerts (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    factory_id text NOT NULL, equipment_id bigint NOT NULL REFERENCES public.cold_chain_equipment(id), alert_time timestamp NOT NULL,
    severity text NOT NULL, min_temp numeric(5,2) NOT NULL, max_temp numeric(5,2) NOT NULL, duration_minutes int NOT NULL,
    status text NOT NULL, acknowledged_at timestamp, acknowledged_by_user_id bigint REFERENCES public.users(id),
    ack_reason text, ack_remark text, resolved_at timestamp, resolved_by_user_id bigint REFERENCES public.users(id), deleted_at timestamp);

CREATE TABLE public.equipment_alerts (id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    factory_id text NOT NULL, equipment_id bigint NOT NULL REFERENCES public.factory_equipment(id), alert_type text NOT NULL,
    level text NOT NULL, status text NOT NULL, message text NOT NULL, details text, triggered_at timestamp NOT NULL,
    acknowledged_at timestamp, acknowledged_by bigint REFERENCES public.users(id), resolved_at timestamp,
    resolved_by bigint REFERENCES public.users(id), resolution_notes text, created_at timestamp NOT NULL, updated_at timestamp NOT NULL,
    deleted_at timestamp);

CREATE TABLE public.attendance_shifts (id text PRIMARY KEY DEFAULT gen_random_uuid()::text, factory_id text NOT NULL,
    shift_code text NOT NULL, shift_name text NOT NULL, start_time time NOT NULL, end_time time NOT NULL,
    is_overnight boolean NOT NULL, is_active boolean NOT NULL, notes text, deleted_at timestamp,
    UNIQUE(factory_id, shift_code));
INSERT INTO public.attendance_shifts (id,factory_id,shift_code,shift_name,start_time,end_time,is_overnight,is_active)
VALUES ('EXISTING-LSM-DAY','LSMDEMO','LSM-DAY','白班',TIME '07:00',TIME '15:00',false,true),
       ('UNRELATED-DAY','F006','LSM-DAY','白班',TIME '07:00',TIME '15:00',false,true);

CREATE TABLE public.accounting_periods (id text PRIMARY KEY, factory_id text NOT NULL, year int NOT NULL,
    month int NOT NULL, status text NOT NULL, approval_workflow_instance_id text, closing_posted_at timestamp,
    deleted_at timestamp, created_at timestamp DEFAULT statement_timestamp(), updated_at timestamp DEFAULT statement_timestamp());
INSERT INTO public.accounting_periods (id,factory_id,year,month,status,approval_workflow_instance_id)
VALUES ('lsm-sep','LSMDEMO',2026,9,'PENDING_CLOSE',NULL), ('lsm-oct','LSMDEMO',2026,10,'PENDING_CLOSE','active-approval'),
       ('f006-sep','F006',2026,9,'PENDING_CLOSE',NULL);
