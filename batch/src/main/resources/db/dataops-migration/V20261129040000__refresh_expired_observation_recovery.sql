-- Preserve every retired observation and committed effect before changing a pending item's identity.
CREATE TABLE refresh_run_attempt (
    run_id uuid NOT NULL,
    ordinal integer NOT NULL,
    capture_id uuid NOT NULL UNIQUE,
    attempt_seq bigint NOT NULL,
    replacement_capture_id uuid NOT NULL UNIQUE,
    replacement_attempt_seq bigint NOT NULL,
    receipt jsonb NOT NULL,
    proposal_states jsonb NOT NULL,
    applied_count integer NOT NULL CHECK (applied_count >= 0),
    already_applied_count integer NOT NULL CHECK (already_applied_count >= 0),
    reason text NOT NULL CHECK (reason = 'OBSERVATION_EXPIRED'),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run_id, ordinal, capture_id),
    FOREIGN KEY (run_id, ordinal) REFERENCES refresh_run_item(run_id, ordinal),
    CHECK (capture_id <> replacement_capture_id),
    CHECK (replacement_attempt_seq = attempt_seq + 1)
);
