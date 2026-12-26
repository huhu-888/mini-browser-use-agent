-- PostgreSQL / psql。只读。默认 public，必须指定 run_id。仅输出计数，不输出页面和访问凭据。
\set ON_ERROR_STOP on
\if :{?schema}
\else
  \set schema public
\endif
BEGIN READ ONLY;
SET LOCAL search_path TO :"schema";
WITH target AS (
  SELECT id, status, steps_used FROM agent_run WHERE id = :'run_id'
), shots AS (
  SELECT seq, step, screenshot_key FROM agent_run_event
  WHERE run_id = :'run_id' AND type = 'artifact.screenshot'
), artifacts AS (
  SELECT seq, step, artifact_key, is_evidence, content_path FROM agent_run_artifact
  WHERE run_id = :'run_id' AND kind = 'SCREENSHOT'
), pairs AS (
  SELECT s.seq AS event_seq, a.seq AS artifact_seq, s.step,
         s.step = a.step AND s.screenshot_key = a.artifact_key AND a.is_evidence
         AND a.artifact_key LIKE 'snap-%'
         AND a.content_path = '/api/runs/' || :'run_id' || '/artifacts/content?seq=' || a.seq AS matched
  FROM shots s FULL JOIN artifacts a USING (seq)
), counts AS (
  SELECT count(event_seq) AS events, count(artifact_seq) AS artifacts,
         count(*) FILTER (WHERE matched IS NOT TRUE) AS mismatches,
         count(DISTINCT step) FILTER (WHERE matched) AS covered_steps
  FROM pairs
)
SELECT t.id, t.status, t.steps_used, c.events, c.artifacts, c.mismatches, c.covered_steps,
       CASE WHEN t.id IS NULL THEN 'RUN_NOT_FOUND'
            WHEN c.mismatches > 0 THEN 'PAIR_MISMATCH'
            WHEN c.events = 0 THEN 'NO_FRAME'
            WHEN c.events <> c.covered_steps OR EXISTS (
                SELECT 1 FROM generate_series(1, greatest(t.steps_used, 1)) AS expected(n)
                WHERE NOT EXISTS (SELECT 1 FROM pairs WHERE step = n AND matched)
            ) THEN 'CHECK_STEPS'
            ELSE 'MATCHED' END AS evidence
FROM counts c LEFT JOIN target t ON true;

SELECT run_id, profile_version, step_index, result FROM profile_observation
WHERE run_id = :'run_id' ORDER BY step_index;
COMMIT;
