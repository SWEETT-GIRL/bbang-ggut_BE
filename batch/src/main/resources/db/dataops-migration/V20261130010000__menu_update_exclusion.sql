CREATE TABLE menu_update_exclusion (
    proposal_id BIGINT PRIMARY KEY REFERENCES change_proposal(id),
    capture_id VARCHAR(64) NOT NULL REFERENCES response_capture(capture_id),
    policy_version TEXT NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL CHECK (payload_sha256 ~ '^[a-f0-9]{64}$'),
    reason VARCHAR(40) NOT NULL CHECK (reason IN ('BEVERAGE_MENU_EXCLUDED', 'MIXED_MENU_SET_EXCLUDED')),
    evidence JSONB NOT NULL CHECK (jsonb_typeof(evidence) = 'object'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_menu_update_exclusion_capture ON menu_update_exclusion(capture_id);
COMMENT ON TABLE menu_update_exclusion IS '관측별 갱신 후보 제외 근거. 운영 메뉴 삭제나 영구 거절이 아니며 새 관측에서는 재판정한다.';
