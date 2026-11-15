-- Freeze the conversation checkpoint for each run so lease recovery uses the same context.
ALTER TABLE agent_run ADD COLUMN context_base_run_id UUID;
