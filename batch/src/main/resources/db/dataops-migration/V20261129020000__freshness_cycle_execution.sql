CREATE TABLE freshness_batch_run (
    run_id uuid PRIMARY KEY,
    identity jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE freshness_batch_stage (
    run_id uuid NOT NULL REFERENCES freshness_batch_run(run_id),
    name text NOT NULL,
    exit_code integer NOT NULL,
    outputs jsonb NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(run_id, name)
);
ALTER TABLE refresh_run ADD COLUMN selected_store_ids text NOT NULL DEFAULT '[]';
