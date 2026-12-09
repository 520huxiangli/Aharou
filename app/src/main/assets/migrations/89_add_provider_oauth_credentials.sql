-- 供应商 OAuth 登录：区分凭据类型，并存加密后的 OAuth 凭据与账号标签。
-- 只加列、不迁移数据；旧行按默认值视为 api_key 供应商，行为与升级前一致。
ALTER TABLE `ai_providers` ADD COLUMN `credential_type` TEXT NOT NULL DEFAULT 'api_key';
ALTER TABLE `ai_providers` ADD COLUMN `oauth_credentials_cipher` TEXT NOT NULL DEFAULT '';
ALTER TABLE `ai_providers` ADD COLUMN `oauth_account_label` TEXT NOT NULL DEFAULT '';
