-- 과거 값의 최초 출처를 복원하지 않는다. 이 메뉴의 이후 가격 갱신에 사용할 출처만 등록한다.
CREATE TABLE menu_price_source_evidence (
    bundle_sha256 VARCHAR(64) PRIMARY KEY CHECK (bundle_sha256 ~ '^[a-f0-9]{64}$'),
    bundle JSONB NOT NULL CHECK (jsonb_typeof(bundle) = 'object'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE menu_price_update_source (
    store_id BIGINT NOT NULL CHECK (store_id > 0),
    menu_id BIGINT NOT NULL CHECK (menu_id > 0),
    external_id TEXT NOT NULL CHECK (external_id ~ '^[0-9]+$'),
    source VARCHAR(20) NOT NULL DEFAULT 'BAEMIN' CHECK (source = 'BAEMIN'),
    source_menu_id TEXT NOT NULL CHECK (length(source_menu_id) BETWEEN 1 AND 128),
    menu_name TEXT NOT NULL CHECK (length(menu_name) BETWEEN 1 AND 255),
    baseline_price INTEGER NOT NULL CHECK (baseline_price >= 0),
    baseline_updated_at TIMESTAMP NOT NULL,
    bundle_sha256 VARCHAR(64) NOT NULL REFERENCES menu_price_source_evidence(bundle_sha256),
    evidence JSONB NOT NULL CHECK (jsonb_typeof(evidence) = 'object'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (store_id, menu_id),
    UNIQUE (store_id, source, source_menu_id)
);
COMMENT ON TABLE menu_price_update_source IS
    '가격 갱신 정책과 검토 근거. 현재 값의 최초 출처 증명이 아니며 설명·삭제·다른 메뉴에 대한 권한을 부여하지 않는다.';
