ALTER TABLE agent_run ADD COLUMN continuation_episode_id BIGINT;

ALTER TABLE creative_turn
    ADD COLUMN continuation_source_episode_id BIGINT,
    ADD COLUMN continuation_source_revision BIGINT,
    ADD COLUMN requested_shot_count INTEGER,
    ADD CONSTRAINT ck_creative_continuation_source CHECK (
        (continuation_source_episode_id IS NULL) = (continuation_source_revision IS NULL)
    ),
    ADD CONSTRAINT ck_creative_requested_shots CHECK (requested_shot_count BETWEEN 1 AND 300);
