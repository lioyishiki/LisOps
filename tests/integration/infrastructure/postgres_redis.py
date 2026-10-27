"""数据库与缓存协议检查：用隔离夹具验证认证、版本及重启持久性。"""

from __future__ import annotations

import time

from common import Context, digest


def postgres(ctx: Context) -> None:
    """检查 PostgreSQL 连接、错误认证和版本，并管理本轮持久化验证数据。

    Args:
        ctx: 包含本次隔离项目、运行模式、私有配置和断言记录的 Context。
    """
    import psycopg
    from psycopg import sql

    service = "postgres"
    args = dict(host="127.0.0.1", port=ctx.port(service),
                dbname=ctx.secret("POSTGRES_DB"), user=ctx.secret("POSTGRES_USER"),
                password=ctx.secret("POSTGRES_PASSWORD"), connect_timeout=8)
    table = "lisops_check_" + ctx.token
    with psycopg.connect(**args, autocommit=True) as connection:
        with connection.cursor() as cursor:
            cursor.execute("SHOW server_version_num")
            version = int(cursor.fetchone()[0])
            ctx.check(service, "server_major_version", 160000 <= version < 170000,
                      major=version // 10000)
            cursor.execute("SHOW server_version")
            actual_version = cursor.fetchone()[0].split()[0]
            expected_version = ctx.expected_version(service)
            ctx.check(service, "server_version", actual_version == expected_version,
                      expected=expected_version, actual=actual_version)
            cursor.execute("SELECT extversion FROM pg_extension WHERE extname='vector'")
            vector = cursor.fetchone()
            ctx.check(service, "vector_extension_version", vector == (ctx.expected_version(service, "pgvectorVersion"),),
                      actual=vector[0] if vector else None)
            if ctx.mode == "probe":
                return
            if ctx.mode == "cleanup":
                cursor.execute(sql.SQL("DROP TABLE IF EXISTS {}") .format(sql.Identifier(table)))
                cursor.execute("SELECT to_regclass(%s)", (table,))
                ctx.check(service, "fixture_removed", cursor.fetchone() == (None,))
                return
            if ctx.mode == "prepare":
                cursor.execute("SELECT to_regclass(%s)", (table,))
                ctx.check(service, "fixture_does_not_preexist", cursor.fetchone() == (None,))
                cursor.execute(sql.SQL("CREATE TABLE {} (id integer PRIMARY KEY, value bytea NOT NULL)")
                               .format(sql.Identifier(table)))
                cursor.execute(sql.SQL("INSERT INTO {} VALUES (1,%s)").format(sql.Identifier(table)),
                               (ctx.payload,))
                rejected = False
                try:
                    with psycopg.connect(**(args | {"password": "invalid-" + ctx.token})):
                        pass
                except psycopg.OperationalError as error:
                    # libpq 认证失败不保证提供 SQLSTATE，使用受限异常属性判断失败。
                    rejected = "password authentication failed" in str(error).lower()
                ctx.check(service, "wrong_password_rejected", rejected)
                ctx.mark_prepared(service, table=table, payload_sha256=digest(ctx.payload))
            else:
                ctx.require_prepared(service)
            cursor.execute(sql.SQL("SELECT value FROM {} ORDER BY id").format(sql.Identifier(table)))
            rows = cursor.fetchall()
            actual = bytes(rows[0][0]) if len(rows) == 1 else b""
            ctx.check(service, "restart_value" if ctx.mode != "prepare" else "write_read_value",
                      len(rows) == 1 and actual == ctx.payload,
                      rows=len(rows), sha256=digest(actual))


def redis(ctx: Context) -> None:
    """检查 Redis 认证、版本及持久化配置，并按模式验证本轮键值。

    Args:
        ctx: 包含本次隔离项目、运行模式、私有配置和断言记录的 Context。
    """
    import redis as library

    service = "redis"
    args = dict(host="127.0.0.1", port=ctx.port(service),
                socket_connect_timeout=8, socket_timeout=8)
    connection = library.Redis(**args, password=ctx.secret("REDIS_PASSWORD"))
    persistent = "lisops:check:" + ctx.token + ":persistent"
    expiring = "lisops:check:" + ctx.token + ":ttl"
    try:
        ctx.check(service, "authenticated_ping", connection.ping() is True)
        actual_version = connection.info("server").get("redis_version")
        expected_version = ctx.expected_version(service)
        ctx.check(service, "server_version", actual_version == expected_version,
                  expected=expected_version, actual=actual_version)
        if ctx.mode == "probe":
            return
        if ctx.mode == "cleanup":
            connection.delete(persistent, expiring)
            ctx.check(service, "fixture_removed", connection.exists(persistent, expiring) == 0)
            return
        persistence = connection.info("persistence")
        ctx.check(service, "aof_enabled", persistence.get("aof_enabled") == 1)
        if ctx.mode == "prepare":
            ctx.check(service, "fixture_does_not_preexist", connection.exists(persistent, expiring) == 0)
            connection.set(persistent, ctx.payload)
            connection.set(expiring, ctx.payload, ex=3)
            for name, password in (("unauthenticated_rejected", None),
                                   ("wrong_password_rejected", "invalid-" + ctx.token)):
                rejected = False
                bad = library.Redis(**args, password=password)
                try:
                    bad.ping()
                except library.AuthenticationError:
                    rejected = True
                finally:
                    bad.close()
                ctx.check(service, name, rejected)
            start = time.monotonic()
            ctx.check(service, "ttl_expires_within_five_seconds",
                      ctx.wait_until(lambda: not connection.exists(expiring), timeout=5),
                      ttl_seconds=3, elapsed_ms=round((time.monotonic() - start) * 1000))
            # everysec 刷盘需要至少一个周期，等待后再交给编排器重启，避免把未刷盘当成数据丢失。
            time.sleep(1.2)
            ctx.mark_prepared(service, key=persistent, payload_sha256=digest(ctx.payload))
        else:
            ctx.require_prepared(service)
        actual = connection.get(persistent)
        ctx.check(service, "restart_value" if ctx.mode != "prepare" else "write_read_value",
                  actual == ctx.payload, sha256=digest(actual or b""))
    finally:
        connection.close()
