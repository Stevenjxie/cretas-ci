ALTER TABLE public.users ADD COLUMN is_active boolean NOT NULL DEFAULT true;
ALTER TABLE public.users ADD COLUMN role_code text NOT NULL DEFAULT 'factory_super_admin';
CREATE TABLE public.attendance_exceptions (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, factory_id text NOT NULL, user_id bigint NOT NULL,
    work_date date NOT NULL, exception_type text NOT NULL, status text NOT NULL, description text,
    delta_minutes integer, notes text, deleted_at timestamp,
    UNIQUE (factory_id, user_id, work_date, exception_type)
);
