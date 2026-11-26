ALTER TABLE image_recipe_version ADD COLUMN storyboard_sources JSONB NOT NULL DEFAULT '[]'::jsonb;
