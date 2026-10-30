-- 分区 DDL 仅由迁移角色拥有的固定函数执行；运行角色不获得 schema CREATE 或表所有权。
CREATE FUNCTION ensure_metric_receipt_partition(received_day date) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER
SET search_path FROM CURRENT SET TimeZone TO 'UTC' SET DateStyle TO 'ISO, YMD' AS $$
DECLARE
    parent_id oid := 'metric_receipts'::regclass;
    partition_schema name;
    partition_name text;
    expected_bound text;
    actual_bound text;
    database_day date := (clock_timestamp() AT TIME ZONE 'UTC')::date;
BEGIN
    -- 边界仅允许今天及刚跨午夜的昨天；拒绝 NULL、未来或任意历史建表请求。
    IF received_day IS NULL OR received_day NOT BETWEEN database_day-1 AND database_day THEN
        RAISE EXCEPTION 'Metric partition date is outside the receiving window' USING ERRCODE='22023';
    END IF;
    SELECT namespace.nspname INTO STRICT partition_schema
      FROM pg_catalog.pg_class parent JOIN pg_catalog.pg_namespace namespace ON namespace.oid=parent.relnamespace
      WHERE parent.oid=parent_id;
    partition_name := 'metric_receipts_' || to_char(received_day,'YYYYMMDD');
    expected_bound := format('FOR VALUES FROM (%L) TO (%L)',
        (received_day::timestamp AT TIME ZONE 'UTC')::text,((received_day+1)::timestamp AT TIME ZONE 'UTC')::text);
    SELECT pg_catalog.pg_get_expr(child.relpartbound,child.oid) INTO actual_bound
      FROM pg_catalog.pg_inherits inheritance JOIN pg_catalog.pg_class child ON child.oid=inheritance.inhrelid
      JOIN pg_catalog.pg_namespace namespace ON namespace.oid=child.relnamespace
      WHERE inheritance.inhparent=parent_id AND namespace.nspname=partition_schema AND child.relname=partition_name;
    IF actual_bound=expected_bound THEN RETURN; END IF;
    -- 只有缺失分区才拿 DDL 锁；正常逐点接收不阻塞父表读写。
    EXECUTE format('LOCK TABLE %I.metric_receipts IN ACCESS EXCLUSIVE MODE',partition_schema);
    SELECT pg_catalog.pg_get_expr(child.relpartbound,child.oid) INTO actual_bound
      FROM pg_catalog.pg_inherits inheritance JOIN pg_catalog.pg_class child ON child.oid=inheritance.inhrelid
      JOIN pg_catalog.pg_namespace namespace ON namespace.oid=child.relnamespace
      WHERE inheritance.inhparent=parent_id AND namespace.nspname=partition_schema AND child.relname=partition_name;
    IF actual_bound=expected_bound THEN RETURN; END IF;
    IF actual_bound IS NOT NULL THEN
        RAISE EXCEPTION 'Metric partition bounds do not match its receiving date' USING ERRCODE='23514';
    END IF;
    -- 不使用 IF NOT EXISTS，避免同名普通表被误认为有效分区。
    EXECUTE format('CREATE TABLE %I.%I PARTITION OF %I.metric_receipts FOR VALUES FROM (%L) TO (%L)',
        partition_schema,partition_name,partition_schema,
        (received_day::timestamp AT TIME ZONE 'UTC')::text,((received_day+1)::timestamp AT TIME ZONE 'UTC')::text);
END $$;

CREATE FUNCTION drop_expired_metric_receipt_partitions() RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER
SET search_path FROM CURRENT SET TimeZone TO 'UTC' SET DateStyle TO 'ISO, YMD' AS $$
DECLARE
    parent_id oid := 'metric_receipts'::regclass;
    partition_schema name;
    candidate record;
    partition_day date;
    cutoff_day date := (clock_timestamp() AT TIME ZONE 'UTC')::date-8;
    expected_bound text;
    actual_bound text;
    is_empty boolean;
    dropped integer := 0;
BEGIN
    SELECT namespace.nspname INTO STRICT partition_schema
      FROM pg_catalog.pg_class parent JOIN pg_catalog.pg_namespace namespace ON namespace.oid=parent.relnamespace
      WHERE parent.oid=parent_id;
    FOR candidate IN
        SELECT child.oid,child.relname FROM pg_catalog.pg_inherits inheritance
        JOIN pg_catalog.pg_class child ON child.oid=inheritance.inhrelid
        JOIN pg_catalog.pg_class parent ON parent.oid=inheritance.inhparent
        JOIN pg_catalog.pg_namespace namespace ON namespace.oid=child.relnamespace
        WHERE parent.oid=parent_id AND namespace.nspname=partition_schema AND child.relkind='r'
          AND child.relowner=parent.relowner AND child.relname ~ '^metric_receipts_[0-9]{8}$'
          AND child.relname<='metric_receipts_' || to_char(cutoff_day,'YYYYMMDD')
        ORDER BY child.relname LIMIT 2
    LOOP
        partition_day := to_date(right(candidate.relname,8),'YYYYMMDD');
        IF to_char(partition_day,'YYYYMMDD')<>right(candidate.relname,8) OR partition_day>cutoff_day THEN CONTINUE; END IF;
        expected_bound := format('FOR VALUES FROM (%L) TO (%L)',
            (partition_day::timestamp AT TIME ZONE 'UTC')::text,((partition_day+1)::timestamp AT TIME ZONE 'UTC')::text);
        -- 父表锁固定分区关系；目标写锁保护验空，防止并发写入或另一清理实例已删除候选。
        EXECUTE format('LOCK TABLE %I.metric_receipts IN ACCESS EXCLUSIVE MODE',partition_schema);
        SELECT pg_catalog.pg_get_expr(child.relpartbound,child.oid) INTO actual_bound
          FROM pg_catalog.pg_inherits inheritance JOIN pg_catalog.pg_class child ON child.oid=inheritance.inhrelid
          WHERE inheritance.inhparent=parent_id AND child.oid=candidate.oid;
        IF actual_bound IS DISTINCT FROM expected_bound THEN CONTINUE; END IF;
        EXECUTE format('LOCK TABLE %I.%I IN ACCESS EXCLUSIVE MODE',partition_schema,candidate.relname);
        EXECUTE format('SELECT NOT EXISTS (SELECT 1 FROM %I.%I LIMIT 1)',partition_schema,candidate.relname) INTO is_empty;
        IF is_empty THEN
            EXECUTE format('DROP TABLE %I.%I',partition_schema,candidate.relname);
            dropped := dropped+1;
        END IF;
    END LOOP;
    RETURN dropped;
END $$;

-- 固定可信 schema，pg_temp 放最后，拒绝调用者通过 search_path 或临时同名对象替换父表。
-- 同一事务移除 PUBLIC 以及部署环境默认授予的其他执行权限；由迁移入口仅授予配置的运行角色。
DO $$
DECLARE maintenance record; grantee_id oid;
BEGIN
    FOR maintenance IN
        SELECT procedure.oid,procedure.proowner,procedure.proacl,
               pg_catalog.format('%I.%I(%s)',namespace.nspname,procedure.proname,
                   pg_catalog.pg_get_function_identity_arguments(procedure.oid)) AS signature
        FROM pg_catalog.pg_proc procedure JOIN pg_catalog.pg_namespace namespace ON namespace.oid=procedure.pronamespace
        WHERE namespace.nspname=current_schema()
          AND procedure.proname IN ('ensure_metric_receipt_partition','drop_expired_metric_receipt_partitions')
    LOOP
        EXECUTE format('ALTER FUNCTION %s SET search_path TO pg_catalog, %I, pg_temp',maintenance.signature,current_schema());
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC',maintenance.signature);
        FOR grantee_id IN SELECT DISTINCT grantee
            FROM pg_catalog.aclexplode(coalesce(maintenance.proacl,pg_catalog.acldefault('f',maintenance.proowner)))
            WHERE grantee<>0 AND grantee<>maintenance.proowner
        LOOP
            EXECUTE format('REVOKE ALL ON FUNCTION %s FROM %I',maintenance.signature,pg_catalog.pg_get_userbyid(grantee_id));
        END LOOP;
    END LOOP;
END $$;

COMMENT ON FUNCTION ensure_metric_receipt_partition(date) IS '仅确保数据库当前 UTC 日或刚跨午夜前一日的指标接收分区；不授予运行角色通用 DDL';
COMMENT ON FUNCTION drop_expired_metric_receipt_partitions() IS '每轮至多删除两个八天以前的合法空指标分区；锁后复核日期范围及空状态';
