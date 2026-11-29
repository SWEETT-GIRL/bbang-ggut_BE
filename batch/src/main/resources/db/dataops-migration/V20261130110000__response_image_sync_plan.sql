CREATE TABLE response_image_sync_plan (
    capture_id varchar(80) PRIMARY KEY REFERENCES response_capture(capture_id),
    plan jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
