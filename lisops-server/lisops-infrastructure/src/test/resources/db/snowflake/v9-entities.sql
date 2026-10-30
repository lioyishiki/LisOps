-- 显式雪花身份覆盖每个实体域、全部关系分支；随机关联键保持各自职责。
DO $$
DECLARE
    usr bigint:='240000000000000001';
    role_id bigint:='240000000000000002';
    group_id bigint:='240000000000000003';
    host_id bigint:='240000000000000004';
    credential_id bigint:='240000000000000005';
    binding_id bigint:='240000000000000006';
    agent_id bigint:='240000000000000007';
    rule_id bigint:='240000000000000008';
    alert_id bigint:='240000000000000009';
    event_id bigint:='240000000000000010';
    attempt_id bigint:='240000000000000011';
    correlation_id uuid:='20000000-0000-0000-0000-000000000001';
    sample_id uuid:='20000000-0000-0000-0000-000000000002';
    spool_generation uuid:='20000000-0000-0000-0000-000000000003';
    generation text:=repeat('g',43);
    received timestamptz:=clock_timestamp();
    labels text:='agentId=240000000000000007&hostId=240000000000000004&metric=cpu.usage';
BEGIN
    INSERT INTO foundation_records(id,label) VALUES('240000000000000020','explicit-snowflake');
    INSERT INTO foundation_events(event_id,payload) VALUES ('message-key','{"id":"old-wire-identity"}');
    INSERT INTO iam_users(id,username,password_hash,recovery_generation)
        VALUES(usr,'migration-user','$argon2id$v=19$historical',generation);
    INSERT INTO iam_sessions(id,session_id,user_id,recovery_generation,authentication_version,created_at,expires_at)
        VALUES('240000000000000021','20000000-0000-0000-0000-000000000004',usr,generation,0,received,received+interval '1 hour');
    INSERT INTO iam_roles(id,code,name) VALUES(role_id,'MIGRATION_ROLE','历史角色');
    INSERT INTO iam_user_roles VALUES(usr,role_id);
    INSERT INTO iam_role_actions VALUES(role_id,'host:read');
    INSERT INTO host_groups(id,name) VALUES(group_id,'历史组');
    INSERT INTO hosts(id,identifier,name,address,platform,group_id)
        VALUES(host_id,'migration-host','历史主机','host.invalid','LINUX',group_id);
    INSERT INTO host_grants(id,host_id,user_id,recovery_generation,created_by)
        VALUES('240000000000000012',host_id,usr,generation,usr);
    INSERT INTO host_grants(id,host_id,role_id,recovery_generation,created_by)
        VALUES('240000000000000013',host_id,role_id,generation,usr);
    INSERT INTO audit_events VALUES('240000000000000014',received,usr::text,
        'host:update','host:'||host_id,'SUCCESS','trace-historical','request-historical',repeat('a',64));
    INSERT INTO audit_events VALUES('240000000000000015',received,'anonymous',
        'login','browser','DENIED','trace-anonymous','request-anonymous',repeat('b',64));
    INSERT INTO registration_credentials(id,host_id,secret_digest,recovery_generation,status,issued_by,issued_at,expires_at,consumed_at)
        VALUES(credential_id,host_id,repeat('c',64),generation,'CONSUMED',usr,received,received+interval '10 minutes',received);
    INSERT INTO registration_bindings(id,credential_id,host_id,recovery_generation,bound_at)
        VALUES(binding_id,credential_id,host_id,generation,received);
    INSERT INTO agents(id,host_id,binding_id,name,platform,secret_digest,recovery_generation)
        VALUES(agent_id,host_id,binding_id,'历史代理','LINUX',repeat('d',64),generation);
    INSERT INTO agent_epoch_allocations(request_id,agent_id,gateway_id,connection_id,recovery_generation,epoch)
        VALUES('20000000-0000-0000-0000-000000000005',agent_id,'gateway-historical','connection-historical',generation,1);
    INSERT INTO agent_presence_outbox(id,agent_id,connection_epoch,status,reason,occurred_at)
        VALUES('240000000000000016',agent_id,1,'OFFLINE','NETWORK',received);
    INSERT INTO metric_dimension_registrations(host_id,agent_id,dimension,alias,canonical_target,device_identity)
        VALUES(host_id,agent_id,'mount','root','/','historical-disk');
    INSERT INTO metric_series_registry(series_key,canonical_labels,host_id,agent_id,metric,retain_until)
        VALUES(repeat('e',64),labels,host_id,agent_id,'cpu.usage',received+interval '7 days');
    INSERT INTO metric_availability VALUES(repeat('e',64),123456789,received,'AVAILABLE',NULL,'{}',received+interval '1 minute');
    INSERT INTO metric_point_keys(point_key,series_key,canonical_labels,collected_at,content_hash,host_id,agent_id,
        recovery_generation,credential_version,first_received_at,storage_hash)
        VALUES(repeat('f',64),repeat('e',64),labels,123456789,repeat('1',64),host_id,agent_id,generation,1,received,repeat('2',64));
    INSERT INTO metric_receipts(point_key,first_received_at,first_sample_age_ms,quality,retry_until,hard_deadline,protect_until,next_check_at)
        VALUES(repeat('f',64),received,0,'{}',received+interval '10 minutes',received+interval '15 minutes',received+interval '7 days 10 minutes',received);
    INSERT INTO metric_sample_associations VALUES(agent_id,sample_id,repeat('f',64));
    INSERT INTO metric_terminal_audits(agent_id,audit_minute,reason,status,storage_outcome,point_count,identity_digest)
        VALUES(agent_id,date_trunc('minute',received),'HARD_DEADLINE','REJECTED','ABSENT_AT_CHECK',1,repeat('3',64));
    INSERT INTO metric_loss_generations(agent_id,spool_generation,last_loss_seq) VALUES(agent_id,spool_generation,1);
    INSERT INTO metric_loss_generation_history(agent_id,spool_generation) VALUES(agent_id,'20000000-0000-0000-0000-000000000006');
    INSERT INTO metric_discard_summaries(agent_id,spool_generation,loss_seq,summary_hash,point_count,reason,incomplete)
        VALUES(agent_id,spool_generation,1,repeat('4',64),1,'BUFFER_FULL',false);
    INSERT INTO metric_discard_points VALUES(agent_id,spool_generation,1,sample_id,repeat('f',64));
    INSERT INTO metric_input_audits(agent_id,audit_minute,observation_count,reason,identity_digest)
        VALUES(agent_id,date_trunc('minute',received),1,'INPUT_INVALID',repeat('5',64));
    INSERT INTO alert_rules(id,host_id,agent_id,name,metric,dimensions,trigger_operator,trigger_threshold,
        recovery_operator,recovery_threshold,severity,enabled)
        VALUES(rule_id,host_id,agent_id,'历史规则','cpu.usage','{}','GT',80,'LT',70,'WARNING',true);
    INSERT INTO alert_rule_revisions(rule_id,version,configuration)
        VALUES(rule_id,0,jsonb_build_object('id',rule_id,'config',jsonb_build_object('hostId',host_id,'agentId',agent_id)));
    INSERT INTO alerts(id,rule_id,rule_version,host_id,agent_id,fingerprint,kind,status,severity,started_at,
        acknowledged_at,acknowledged_by,reason)
        VALUES(alert_id,rule_id,0,host_id,agent_id,repeat('6',64),'THRESHOLD','ACKNOWLEDGED','WARNING',received,received,usr,'TRIGGERED');
    INSERT INTO alert_evaluation_state(rule_id,rule_version,active_alert_id,no_data_alert_id)
        VALUES(rule_id,0,alert_id,alert_id);
    INSERT INTO alert_events(id,alert_id,host_id,event_type,occurred_at) VALUES(event_id,alert_id,host_id,'TRIGGERED',received);
    INSERT INTO alert_outbox(event_id,payload,current_attempt)
        VALUES(event_id,'  {"eventId":"240000000000000010","alertId":"240000000000000009","hostId":"240000000000000004"}  ',attempt_id);
    INSERT INTO alert_publish_attempts(id,event_id,attempt_no,channel_generation,publish_sequence,routing_key,body_hash,started_at,deadline)
        VALUES(attempt_id,event_id,1,'20000000-0000-0000-0000-000000000007',1,'alert.triggered',repeat('7',64),received,received+interval '1 minute');
    INSERT INTO alert_consumer_inbox(consumer_name,event_id) VALUES('notifications',event_id);
    INSERT INTO alert_notifications(id,event_id,user_id,host_id,alert_id,event_type,occurred_at)
        VALUES('240000000000000017',event_id,usr,host_id,alert_id,'TRIGGERED',received);
    INSERT INTO alert_consume_failures(event_id,reason) VALUES(event_id,'RETRY');
    INSERT INTO host_operation_changes(id,host_id,actor_id,action,outcome,correlation_id,safe_fields)
        VALUES('240000000000000018',host_id,usr,'host:update','SUCCESS','historical-correlation',jsonb_build_object('groupId',group_id));
    INSERT INTO diagnostic_evidence(id,host_id,agent_id,connection_epoch,correlation_id,evidence_type,source,
        collected_at,received_at,expires_at,owner_id,authorization_scope,policy_version,object_key,object_size,sha256,
        truncated,quality,status,next_cleanup_at)
        VALUES('240000000000000019',host_id,agent_id,1,correlation_id,'PROCESSES','agent',received,
        received,received+interval '604800 seconds',usr,jsonb_build_object('userId',usr,'hostId',host_id,'roleIds',jsonb_build_array(role_id)),
        'v1','evidence/240000000000000019.json',123,repeat('8',64),false,'{}','READY',received);
    INSERT INTO evidence_quota_locks VALUES('user:'||usr,correlation_id,received+interval '1 minute'),('host:'||host_id,correlation_id,received+interval '1 minute');
    INSERT INTO evidence_request_history(id,correlation_id,user_id,host_id) VALUES('240000000000000022',correlation_id,usr,host_id);
END $$;
