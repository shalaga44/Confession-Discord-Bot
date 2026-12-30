CREATE TABLE IF NOT EXISTS confession_channels (
    guild_id INTEGER NOT NULL,
    channel_id INTEGER NOT NULL,
    PRIMARY KEY (guild_id, channel_id)
);

ALTER TABLE confessions
ADD COLUMN spoiler_image INTEGER NOT NULL DEFAULT 1;

ALTER TABLE confessions
ADD COLUMN hide_codename INTEGER NOT NULL DEFAULT 1;

ALTER TABLE confessions
ADD COLUMN review_status TEXT NULL;

ALTER TABLE confessions
ADD COLUMN review_channel_id INTEGER NULL;

ALTER TABLE confessions
ADD COLUMN review_message_id INTEGER NULL;

CREATE INDEX IF NOT EXISTS idx_confessions_pending_review
ON confessions(guild_id, review_status, created_at);
