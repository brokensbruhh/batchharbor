-- One year of history: 100,000 executions, 1,000,000 steps, 300,000 parameters.
-- For an empty database only. N counts from the newest to the oldest, ids grow with time.
INSERT INTO BATCH_JOB_INSTANCE
SELECT 100001 - N, 0, 'job' || N % 20, (100001 - N)::text FROM generate_series(1, 100000) N;

INSERT INTO BATCH_JOB_EXECUTION
SELECT 100001 - N, 0, 100001 - N, T, T, CASE WHEN N = 90000 THEN NULL ELSE T + INTERVAL '1 minute' END,
       CASE WHEN N = 90000 THEN 'STARTED' WHEN N % 50 = 0 THEN 'FAILED' ELSE 'COMPLETED' END,
       'X', CASE WHEN N % 50 = 0 THEN REPEAT('x', 2500) ELSE '' END, T
FROM (SELECT N, LOCALTIMESTAMP - N * INTERVAL '5 minutes' AS T FROM generate_series(1, 100000) N) S;

INSERT INTO BATCH_STEP_EXECUTION
SELECT (100001 - N) * 10 + I, 0, 'step' || I, 100001 - N, T, T, T + INTERVAL '6 seconds', 'COMPLETED',
       1, 1, 0, 1, 0, 0, 0, 0, 'X', '', T
FROM (SELECT N, I, LOCALTIMESTAMP - N * INTERVAL '5 minutes' + I * INTERVAL '6 seconds' AS T
      FROM generate_series(1, 100000) N, generate_series(0, 9) I) S;

INSERT INTO BATCH_JOB_EXECUTION_PARAMS
SELECT 100001 - N, 'p' || I, 'java.lang.String', 'value', 'Y'
FROM generate_series(1, 100000) N, generate_series(0, 2) I;

INSERT INTO BATCHHARBOR_NODE
SELECT 'bench', 'app-9', T, T FROM (SELECT (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') - INTERVAL '1 day' AS T) S;

INSERT INTO BATCHHARBOR_EXECUTION_NODE
SELECT 100001 - N, 'bench', CASE WHEN N = 90000 THEN NULL
       ELSE (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') - N * INTERVAL '5 minutes' + INTERVAL '1 minute' END, NULL
FROM generate_series(1, 100000) N;

ANALYZE;
