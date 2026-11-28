-- Migration V7: Update deployment statuses to new lifecycle enum values
UPDATE deployments SET status = 'DEPLOYED' WHERE status = 'RUNNING';
UPDATE deployments SET status = 'FAILED' WHERE status = 'ROLLED_BACK';
