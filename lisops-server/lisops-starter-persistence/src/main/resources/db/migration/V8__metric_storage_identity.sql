-- 原始全精度内容摘要保持不变；独立存储摘要仅描述锁定 VM 的单值数值编码。
ALTER TABLE metric_point_keys ADD COLUMN storage_hash varchar(64);
ALTER TABLE metric_point_keys ADD CONSTRAINT metric_point_storage_hash_valid
    CHECK (storage_hash IS NULL OR storage_hash ~ '^[0-9a-f]{64}$');

COMMENT ON COLUMN metric_point_keys.storage_hash IS
    'VM v1.154.1 编码后的内容摘要；历史空值仅由相同原始 content_hash 的重传补齐，不保存指标值';

-- 历史原始身份仍完全不可变，只开放一次 NULL 到有效摘要的单列补齐。
-- 比较其余全部列，避免未来新增身份字段后遗漏不可变约束。
CREATE OR REPLACE FUNCTION protect_metric_point_key() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.storage_hash IS NULL AND NEW.storage_hash IS NOT NULL
        AND (pg_catalog.to_jsonb(NEW)-'storage_hash') IS NOT DISTINCT FROM (pg_catalog.to_jsonb(OLD)-'storage_hash') THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'Metric point identity is immutable' USING ERRCODE='23514';
END $$;
