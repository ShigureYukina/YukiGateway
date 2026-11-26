-- =====================================================================================
-- V2：密钥列扩容 + 平台 API Key 的确定性查找索引
--
-- 由来：原先这份内容叫 migration_v2_security_hardening.sql，靠人工 phabricator 执行。
-- 引入 Flyway 后拆成两半：
--   1. 结构变更（本文件）—— 纯 DDL，与数据无关，可以自动跑；
--   2. DROP INDEX uk_tenant_api_key_value —— 必须等 SecretMigrationRunner 回填完
--      api_key_hash 才能执行，见文件末尾说明，刻意不放进自动迁移。
--
-- 与旧脚本的差别：旧脚本要求先跑一条体检 SQL 确认没有重复 api_key 再继续。
-- 那条体检针对的是"旧库上 api_key 是唯一键、但历史数据可能被手工改坏"的情况。
-- 新建库由 V1 直接建成最终形态，不存在这个问题；存量库若真有重复行，
-- 下面的 ADD UNIQUE KEY 会直接失败并把整个迁移事务回滚 —— 失败得很响，不会写坏数据。
-- =====================================================================================

-- -------------------------------------------------------------------------------------
-- 1. 上游凭证列扩容
--    GCM 密文长度 ≈ 7(前缀) + 4*ceil((L+28)/3)。provider_credential 按明文 350 字节算 ≈ 511，
--    原来的 512 卡死在边界上；扩到 1024 留出余量。
--    唯一键不含 api_key（分别是 (tenant_id,provider) 与 (tenant_id,provider,key_id)），
--    所以随机 IV 导致的密文不固定不会破坏约束。
-- -------------------------------------------------------------------------------------
ALTER TABLE provider_credential
    MODIFY api_key VARCHAR(1024) NOT NULL COMMENT '上游 API Key，enc:v1: 前缀表示 AES-GCM 加密';

ALTER TABLE provider_credential_key
    MODIFY api_key VARCHAR(1024) NOT NULL COMMENT '上游 API Key，enc:v1: 前缀表示 AES-GCM 加密';

-- -------------------------------------------------------------------------------------
-- 2. 平台 API Key 列扩容 + 新增确定性查找索引
--    tenant_api_key 原来 255 字节，密文在明文 160 字节时就会溢出，扩到 512。
--    api_key_hash = HMAC-SHA256(主密钥, 明文 Key) 的 64 位十六进制。
--    为什么要它：加密用随机 IV，同一个 Key 两次入库得到不同密文，
--    于是 api_key 上的唯一约束与"按 Key 查行"同时失效，必须换一个确定性的查找键。
-- -------------------------------------------------------------------------------------
ALTER TABLE tenant_api_key
    MODIFY api_key VARCHAR(512) NOT NULL COMMENT '平台 API Key，enc:v1: 前缀表示 AES-GCM 加密，兼容明文';

-- 存量库可能已经有这一列（手工执行过旧脚本）。用存储过程做"不存在才加"，
-- 因为 MySQL 的 ADD COLUMN 没有 IF NOT EXISTS 语法，而 Flyway 要求迁移可重复验证。
SET @col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'tenant_api_key'
      AND COLUMN_NAME = 'api_key_hash'
);
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE tenant_api_key ADD COLUMN api_key_hash CHAR(64) NULL COMMENT ''HMAC-SHA256(主密钥, 明文 Key)，用于确定性查找'' AFTER api_key',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- -------------------------------------------------------------------------------------
-- 3. 换唯一键：从"密文唯一"改成"哈希唯一"
--    先建 hash 唯一键。此时 hash 允许 NULL，而 MySQL 唯一键对多个 NULL 不判重，
--    所以未回填的行不会互相冲突；等 SecretMigrationRunner 回填完成，这列才真正承担约束。
-- -------------------------------------------------------------------------------------
SET @idx_exists := (
    SELECT COUNT(*) FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'tenant_api_key'
      AND INDEX_NAME = 'uk_tenant_api_key_hash'
);
SET @ddl := IF(@idx_exists = 0,
    'ALTER TABLE tenant_api_key ADD UNIQUE KEY uk_tenant_api_key_hash (api_key_hash)',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- =====================================================================================
-- ⚠️ 刻意不做的一步：删掉旧唯一键 uk_tenant_api_key_value
--
-- 旧脚本要求"等 SecretMigrationRunner 回填完、确认所有行 api_key_hash 非空之后再手工执行"。
-- 这个等待条件在 Flyway 里表达不出来 —— Flyway 在应用启动之前跑完，
-- 而回填发生在应用启动之后。硬塞进自动迁移会让没回填的行直接失去唯一约束。
--
-- 因此这一步留作手工操作，回填完成后执行：
--     SELECT COUNT(*) FROM tenant_api_key WHERE api_key_hash IS NULL;   -- 必须为 0
--     ALTER TABLE tenant_api_key DROP INDEX uk_tenant_api_key_value;
--
-- 不做也不会出错：两个唯一键并存时，新的 hash 键已经能挡住重复的平台 Key，
-- 旧键只是多占一个索引、多一次插入校验。
-- =====================================================================================
