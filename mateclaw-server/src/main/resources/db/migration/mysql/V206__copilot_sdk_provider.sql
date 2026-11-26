INSERT INTO mate_model_provider (
    provider_id, name, api_key_prefix, chat_model, generate_kwargs,
    is_custom, is_local, support_model_discovery, support_connection_check,
    freeze_url, require_api_key, auth_type, create_time, update_time
)
SELECT 'copilot', 'GitHub Copilot', '', 'CopilotChatModel', '{}',
       FALSE, FALSE, TRUE, FALSE, TRUE, FALSE, 'sdk-runtime',
       CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
WHERE NOT EXISTS (
    SELECT 1 FROM mate_model_provider WHERE provider_id = 'copilot'
);
