CREATE TABLE response_auto_apply_outbox (
    capture_id varchar(64) PRIMARY KEY REFERENCES response_auto_apply(capture_id),
    event_id uuid NOT NULL UNIQUE,
    store_id bigint NOT NULL,
    approved_proposals jsonb NOT NULL CHECK (jsonb_typeof(approved_proposals) = 'array'),
    created_at timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz,
    completed_at timestamptz,
    result jsonb,
    CHECK ((completed_at IS NULL) = (result IS NULL))
);

CREATE INDEX response_auto_apply_outbox_unpublished ON response_auto_apply_outbox(created_at, event_id)
    WHERE published_at IS NULL AND result IS NULL;
