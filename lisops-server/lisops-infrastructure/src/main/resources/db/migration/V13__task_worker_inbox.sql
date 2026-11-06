-- Worker 先持久化收件箱再确认消费，网关发送失败仍可重取同一执行尝试。
CREATE TABLE task_worker_inbox (
    event_id bigint PRIMARY KEY CHECK (event_id > 0),
    task_id bigint NOT NULL CHECK (task_id > 0),
    recovery_generation varchar(64) NOT NULL,
    status varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','DONE','REVIEW')),
    lease_owner varchar(128),
    lease_version bigint NOT NULL DEFAULT 0 CHECK (lease_version >= 0),
    lease_until timestamptz,
    next_attempt_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    failure_count integer NOT NULL DEFAULT 0 CHECK (failure_count >= 0),
    last_reason varchar(128),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at timestamptz
);
CREATE INDEX task_worker_inbox_due_idx ON task_worker_inbox (next_attempt_at,event_id) WHERE status='PENDING';
COMMENT ON TABLE task_worker_inbox IS '任务工人持久收件箱：消费确认不等于执行确认，旧租约不可覆盖新工人结果';
COMMENT ON COLUMN task_worker_inbox.event_id IS '控制面outbox雪花事件主键，作为幂等收件箱主键';
COMMENT ON COLUMN task_worker_inbox.task_id IS '逻辑关联任务雪花主键，不建立物理外键';
COMMENT ON COLUMN task_worker_inbox.recovery_generation IS '消息创建时的可信恢复代际，派发前由控制面重新核验';
COMMENT ON COLUMN task_worker_inbox.status IS '待处理PENDING、权威终态DONE、自动重试耗尽REVIEW';
COMMENT ON COLUMN task_worker_inbox.lease_owner IS '当前领取进程的随机身份，不是数据库实体主键';
COMMENT ON COLUMN task_worker_inbox.lease_version IS '每次领取递增的栅栏版本，迟到结果不得覆盖';
COMMENT ON COLUMN task_worker_inbox.lease_until IS '数据库时间判定的三十秒工人租约';
COMMENT ON COLUMN task_worker_inbox.next_attempt_at IS '下一次允许处理的数据库时间';
COMMENT ON COLUMN task_worker_inbox.failure_count IS '连续传输失败次数，离线或容量等待不消耗失败预算';
COMMENT ON COLUMN task_worker_inbox.last_reason IS '固定安全原因码，禁止保存命令输出和凭据';
COMMENT ON COLUMN task_worker_inbox.created_at IS '收件箱首次持久接收时间';
COMMENT ON COLUMN task_worker_inbox.completed_at IS '权威终态或自动重试耗尽时间，保留记录供人工处置';
