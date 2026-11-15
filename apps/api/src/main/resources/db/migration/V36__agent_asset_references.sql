ALTER TABLE agent_chat_message ADD COLUMN asset_references JSONB NOT NULL DEFAULT '[]'::jsonb;
