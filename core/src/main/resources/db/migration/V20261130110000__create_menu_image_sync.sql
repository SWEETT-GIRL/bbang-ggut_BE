CREATE TABLE menu_image_sync_request (
    request_id uuid PRIMARY KEY,
    menu_id bigint REFERENCES menu(id),
    target_type varchar(16) NOT NULL,
    store_id bigint NOT NULL REFERENCES store(id),
    observed_at timestamptz NOT NULL,
    payload jsonb NOT NULL,
    baseline jsonb NOT NULL DEFAULT '[]',
    status varchar(24) NOT NULL DEFAULT 'QUEUED',
    reason varchar(80),
    attempts integer NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT image_sync_target CHECK
        ((target_type='MENU' AND menu_id IS NOT NULL) OR (target_type='STORE' AND menu_id IS NULL)),
    CONSTRAINT menu_image_sync_status CHECK (status IN
        ('QUEUED','WAITING','RETRY','CLEANUP','COMPLETED','SUPERSEDED','HELD'))
);
CREATE TABLE menu_image_sync_head (
    target_type varchar(16) NOT NULL,
    target_id bigint NOT NULL,
    menu_id bigint REFERENCES menu(id),
    request_id uuid NOT NULL REFERENCES menu_image_sync_request(request_id),
    observed_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(target_type,target_id),
    CONSTRAINT image_sync_head_target CHECK
        ((target_type='MENU' AND menu_id IS NOT NULL AND menu_id=target_id)
            OR (target_type='STORE' AND menu_id IS NULL))
);
CREATE TABLE menu_image_sync_asset (
    aws_key varchar(255) NOT NULL,
    request_id uuid NOT NULL REFERENCES menu_image_sync_request(request_id),
    ordinal integer NOT NULL,
    source_url varchar(500) NOT NULL,
    content_hash varchar(64) NOT NULL,
    mime_type varchar(50) NOT NULL,
    status varchar(24) NOT NULL DEFAULT 'PREPARED',
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(request_id, ordinal, aws_key),
    CONSTRAINT menu_image_sync_asset_status CHECK (status IN ('PREPARED','UPLOADED','DONE','FAILED','RETIRED'))
);
CREATE INDEX menu_image_sync_asset_request ON menu_image_sync_asset(request_id, ordinal);
CREATE INDEX menu_image_sync_asset_key ON menu_image_sync_asset(aws_key);
CREATE TABLE menu_image_sync_cleanup (
    aws_key varchar(255) NOT NULL,
    request_id uuid NOT NULL REFERENCES menu_image_sync_request(request_id),
    status varchar(24) NOT NULL DEFAULT 'PENDING',
    revision bigint NOT NULL DEFAULT 0,
    attempts integer NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(request_id, aws_key),
    CONSTRAINT menu_image_sync_cleanup_status CHECK (status IN ('PENDING','DELETED','REFERENCED'))
);
CREATE INDEX menu_image_sync_cleanup_key ON menu_image_sync_cleanup(aws_key);
CREATE INDEX menu_image_sync_due ON menu_image_sync_request(next_attempt_at)
    WHERE status IN ('QUEUED','WAITING','RETRY','CLEANUP');
