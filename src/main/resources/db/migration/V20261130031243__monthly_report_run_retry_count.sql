-- 월간보고서 작업의 재시도 회차. 어드민이 "재시도"를 누를 때마다 오른다.
-- Spring Batch 의 JobInstance 는 (runId, round) 로 구분한다 — 같은 회차는 실패·중단 시 이어서 돌고,
-- 끝난 회차를 다시 띄우면 거절된다. 회차가 없으면 재시도한 작업을 다시 돌릴 수 없다.
ALTER TABLE monthly_report_run ADD COLUMN IF NOT EXISTS retry_count integer NOT NULL DEFAULT 0;
