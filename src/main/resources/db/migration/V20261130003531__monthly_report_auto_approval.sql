-- 월간보고서 자동 승인(검토 시간 안에 아무도 막지 않으면 발행).
-- auto_approval_held_at: 사람이 보류했거나, 조건이 어긋나 자동 승인을 포기한 시각. 값이 있으면 수동 승인으로만 나간다.
-- review_notified_at: 초안 생성 요약을 운영 채널에 알린 시각. 요약을 한 번만 보내고, 알린 뒤 일정 시간이 지나야 자동 승인한다.
ALTER TABLE monthly_report_run ADD COLUMN IF NOT EXISTS auto_approval_held_at timestamptz;
ALTER TABLE monthly_report_run ADD COLUMN IF NOT EXISTS auto_approval_hold_reason varchar(40);
ALTER TABLE monthly_report_run ADD COLUMN IF NOT EXISTS review_notified_at timestamptz;
