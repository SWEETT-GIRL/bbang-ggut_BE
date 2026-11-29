ALTER TABLE menu_image_sync_request ADD COLUMN target_type varchar(16) NOT NULL DEFAULT 'MENU';
ALTER TABLE menu_image_sync_request ALTER COLUMN menu_id DROP NOT NULL;
ALTER TABLE menu_image_sync_request ADD CONSTRAINT image_sync_target CHECK
    ((target_type='MENU' AND menu_id IS NOT NULL) OR (target_type='STORE' AND menu_id IS NULL));
UPDATE menu_image_sync_request SET payload=payload || '{"targetType":"MENU","replaceMissing":true}'::jsonb;

ALTER TABLE menu_image_sync_head ADD COLUMN target_type varchar(16) NOT NULL DEFAULT 'MENU';
ALTER TABLE menu_image_sync_head ADD COLUMN target_id bigint;
UPDATE menu_image_sync_head SET target_id=menu_id;
ALTER TABLE menu_image_sync_head ALTER COLUMN target_id SET NOT NULL;
ALTER TABLE menu_image_sync_head DROP CONSTRAINT menu_image_sync_head_pkey;
ALTER TABLE menu_image_sync_head ALTER COLUMN menu_id DROP NOT NULL;
ALTER TABLE menu_image_sync_head ADD PRIMARY KEY(target_type,target_id);
ALTER TABLE menu_image_sync_head ADD CONSTRAINT image_sync_head_target CHECK
    ((target_type='MENU' AND menu_id=target_id) OR (target_type='STORE' AND menu_id IS NULL));
