ALTER TABLE menu_image_sync_request
    ADD COLUMN dispatch_generation bigint NOT NULL DEFAULT 0,
    ADD COLUMN published_generation bigint,
    ADD COLUMN dispatch_published_at timestamptz;
