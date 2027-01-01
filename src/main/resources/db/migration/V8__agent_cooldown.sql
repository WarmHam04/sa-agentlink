ALTER TABLE agentlink_agent_registry
    ADD COLUMN cooldown_until TIMESTAMP WITH TIME ZONE;

ALTER TABLE agentlink_agent_registry
    ADD COLUMN cooldown_reason TEXT;

CREATE INDEX idx_agentlink_agent_cooldown ON agentlink_agent_registry (cooldown_until);
