-- Every replica runs four queries on dsp_job every 2 s: its heartbeat and its cancel requests (its
-- unfinished jobs), the jobs of replicas that stopped (unfinished jobs not touched for a while),
-- and the finished jobs past their retention. Each read the whole table, results included: with a
-- day of jobs (20,000), about 8 ms and 3,300 pages each. Unfinished jobs are few, so a partial
-- index holds only them; finished_at is set once, when a job ends.
CREATE INDEX dsp_job_unfinished ON dsp_job (replica, updated_at) WHERE status IN ('QUEUED', 'RUNNING');
CREATE INDEX dsp_job_finished ON dsp_job (finished_at) WHERE finished_at IS NOT NULL;
