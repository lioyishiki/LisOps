"""RabbitMQ 协议检查：保留真实 AMQP 返回与确认的观察顺序，并验证隔离拓扑和消息持久性。"""

from __future__ import annotations

import base64
import json
import re
import uuid
import urllib.parse

from common import Context, digest, json_body, request


def confirmed_publish(ctx: Context, exchange: str, routing_key: str,
                      event_id: str) -> dict:
    """在同一异步信道采集 Basic.Return 和 Basic.Ack，并核对本次发布身份。

    Args:
        ctx: 包含本次隔离项目、运行模式、私有配置和断言记录的 Context。
        exchange: 本次发布实际使用的隔离交换器名称。
        routing_key: 用于检查绑定存在或缺失场景的路由键。
        event_id: 本次合成事件的稳定业务标识，用于核对发布关联和落库幂等。

    Returns:
        记录本次协议事件、是否退回、发布尝试标识及事件标识的字典。

    Raises:
        CheckFailure: 未取得本次发布的 Ack，或 Return 的尝试标识、事件标识及摘要不匹配。
    """
    import pika

    attempt = str(uuid.uuid4())
    generation = str(uuid.uuid4())
    events = []
    failure = []
    connection = None
    channel = None
    completed = False
    parameters = pika.ConnectionParameters(
        host="127.0.0.1", port=ctx.port("rabbitmq"),
        virtual_host=ctx.env.get("RABBITMQ_DEFAULT_VHOST", "/"),
        credentials=pika.PlainCredentials(ctx.secret("RABBITMQ_DEFAULT_USER"),
                                          ctx.secret("RABBITMQ_DEFAULT_PASS")),
        connection_attempts=1, socket_timeout=8, stack_timeout=12,
        blocked_connection_timeout=10, heartbeat=20)

    def stop(error=None):
        """幂等结束异步发布，记录安全错误码并关闭连接或事件循环。

        Args:
            error: 可选固定故障码；提供时追加到本次发布失败列表。
        """
        nonlocal completed
        if completed:
            return
        completed = True
        if error:
            failure.append(error)
        if connection and connection.is_open:
            connection.close()
        elif connection:
            connection.ioloop.stop()

    def returned(_channel, method, properties, body):
        """记录退回事件顺序、发布尝试标识和负载摘要。

        Args:
            _channel: pika 回调传入的发布信道，本回调不读取其值。
            method: Basic.Return 方法对象，提供服务端 reply_code。
            properties: 退回消息的属性，含发布尝试标识和 message_id。
            body: 退回消息的原始负载，用于计算完整性摘要。
        """
        returned_attempt = (properties.headers or {}).get("publishAttemptId")
        events.append({"order": len(events) + 1, "method": "Basic.Return",
                       "publish_attempt_id": returned_attempt,
                       "event_id": properties.message_id,
                       "reply_code": method.reply_code, "payload_sha256": digest(body)})

    def confirmation(frame):
        """记录服务端确认及信道代次后结束本次发布。

        Args:
            frame: 携带 Basic.Ack 或 Basic.Nack 方法及交付序号的确认帧。
        """
        method = frame.method
        events.append({"order": len(events) + 1, "method": method.NAME,
                       "channel_generation": generation, "delivery_tag": method.delivery_tag,
                       "multiple": bool(method.multiple), "publish_sequence": 1})
        stop()

    def ready(_frame):
        """确认模式就绪后，以 mandatory 和持久化属性发布合成消息。

        Args:
            _frame: 确认模式就绪回调帧，本回调不读取其值。
        """
        channel.basic_publish(
            exchange=exchange, routing_key=routing_key, body=ctx.payload, mandatory=True,
            properties=pika.BasicProperties(delivery_mode=2, content_type="application/octet-stream",
                                            message_id=event_id,
                                            headers={"publishAttemptId": attempt}))

    def opened_channel(result):
        """保存信道并注册退回、关闭及发布确认回调。

        Args:
            result: pika 打开的异步 Channel，供后续注册确认和退回回调。
        """
        nonlocal channel
        channel = result
        channel.add_on_return_callback(returned)
        channel.add_on_close_callback(lambda _channel, _reason: stop("channel_closed"))
        channel.confirm_delivery(confirmation, callback=ready)

    def opened(result):
        """连接打开后请求本次发布使用的信道。

        Args:
            result: 已经打开的 pika SelectConnection。
        """
        result.channel(on_open_callback=opened_channel)

    def closed(result, _reason):
        """区分正常完成与提前断开，并停止事件循环。

        Args:
            result: 已经关闭的 pika SelectConnection，仍用于停止其事件循环。
            _reason: pika 传入的连接关闭原因，避免把底层文本写入报告而不读取。
        """
        if not completed:
            failure.append("connection_closed_before_confirm")
        result.ioloop.stop()

    connection = pika.SelectConnection(parameters, on_open_callback=opened,
                                       on_open_error_callback=lambda _connection, _error: stop("connect_failed"),
                                       on_close_callback=closed)
    connection.ioloop.call_later(15, lambda: stop("confirm_timeout"))
    try:
        connection.ioloop.start()
    finally:
        connection.ioloop.close()
    ctx.check("rabbitmq", "publish_confirm_received", not failure and any(
        item["method"] == "Basic.Ack" and item["delivery_tag"] == 1 for item in events),
        publish_attempt_id=attempt, event_id=event_id, channel_generation=generation,
        publish_sequence=1, mandatory=True, delivery_mode=2, protocol_events=events,
        failure_codes=failure)
    # 收到 Ack 仍可能同时发生退回；必须核对本次发布尝试，不能仅凭事件 ID 判断已路由。
    returned_events = [item for item in events if item["method"] == "Basic.Return"]
    for item in returned_events:
        ctx.check("rabbitmq", "return_correlates_to_same_publish_attempt",
                  item["publish_attempt_id"] == attempt and item["event_id"] == event_id and
                  item["payload_sha256"] == digest(ctx.payload),
                  publish_attempt_id=attempt, reply_code=item["reply_code"])
    return {"events": events, "returned": bool(returned_events), "attempt": attempt,
            "event_id": event_id}


def rabbitmq(ctx: Context) -> None:
    """检查 RabbitMQ 认证、版本、拓扑、发布路由和消息重启持久性。

    Args:
        ctx: 包含本次隔离项目、运行模式、私有配置和断言记录的 Context。
    """
    import pika

    service = "rabbitmq"
    vhost = ctx.env.get("RABBITMQ_DEFAULT_VHOST", "/")
    exchange = "lisops.check." + ctx.token
    queue = exchange
    routing_key = "fixture"
    credential = base64.b64encode((ctx.secret("RABBITMQ_DEFAULT_USER") + ":" +
                                   ctx.secret("RABBITMQ_DEFAULT_PASS")).encode()).decode()
    headers = {"Authorization": "Basic " + credential}
    encoded_vhost = urllib.parse.quote(vhost, safe="")

    def management(path, wrong=False):
        """向管理接口发送正常或故意错误的认证请求。

        Args:
            path: RabbitMQ 管理接口的相对请求路径。
            wrong: 为 True 时改用本次构造的错误密码，以验证认证拒绝。

        Returns:
            管理接口的 HTTP 状态码和响应字节二元组。
        """
        used_headers = headers
        if wrong:
            invalid = base64.b64encode((ctx.secret("RABBITMQ_DEFAULT_USER") +
                                       ":invalid-" + ctx.token).encode()).decode()
            used_headers = {"Authorization": "Basic " + invalid}
        return request(ctx.url("rabbitmq_management", path), headers=used_headers)

    status, body = management("/api/overview")
    ctx.check(service, "management_authenticated", status == 200, http_status=status)
    actual_version = str(json_body(body).get("rabbitmq_version", ""))
    major = actual_version.split(".")[0]
    ctx.check(service, "server_major_version", major == "4", major=major)
    expected_version = ctx.expected_version(service)
    ctx.check(service, "server_version", actual_version == expected_version,
              expected=expected_version, actual=actual_version)
    parameters = pika.ConnectionParameters(
        host="127.0.0.1", port=ctx.port(service), virtual_host=vhost,
        credentials=pika.PlainCredentials(ctx.secret("RABBITMQ_DEFAULT_USER"),
                                          ctx.secret("RABBITMQ_DEFAULT_PASS")),
        connection_attempts=1, socket_timeout=8, blocked_connection_timeout=10, heartbeat=20)
    connection = pika.BlockingConnection(parameters)
    try:
        channel = connection.channel()
        ctx.check(service, "amqp_connection", channel.is_open,
                  amqp_port=ctx.port(service), management_port=ctx.port("rabbitmq_management"))
        if ctx.mode == "probe":
            return
        if ctx.mode == "cleanup":
            # 只清理从本轮隔离身份确定性派生的队列和交换机。
            for kind, resource in (("queues", queue), ("exchanges", exchange)):
                path = "/api/" + kind + "/" + encoded_vhost + "/" + urllib.parse.quote(resource, safe="")
                status, _ = request(ctx.url("rabbitmq_management", path), method="DELETE", headers=headers)
                ctx.check(service, kind + "_delete", status in (204, 404), http_status=status)
                status, _ = management(path)
                ctx.check(service, kind + "_fixture_removed", status == 404, http_status=status)
            return

        if ctx.mode == "prepare":
            status, _ = management("/api/queues/" + encoded_vhost + "/" +
                                   urllib.parse.quote(queue, safe=""))
            ctx.check(service, "fixture_does_not_preexist", status == 404)
            channel.exchange_declare(exchange=exchange, exchange_type="direct", durable=True,
                                     auto_delete=False, arguments={})
            channel.queue_declare(queue=queue, durable=True, exclusive=False,
                                  auto_delete=False, arguments={})
            channel.queue_bind(queue=queue, exchange=exchange, routing_key=routing_key)
        else:
            ctx.require_prepared(service)
        topology = {}
        for kind, resource in (("exchanges", exchange), ("queues", queue)):
            status, body = management("/api/" + kind + "/" + encoded_vhost + "/" +
                                      urllib.parse.quote(resource, safe=""))
            ctx.check(service, kind + "_exists", status == 200)
            item = json_body(body)
            arguments = item.get("arguments") or {}
            effective = item.get("effective_policy_definition") or {}
            valid = item.get("durable") is True and not item.get("auto_delete", False)
            if kind == "queues":
                valid = valid and not item.get("exclusive", False)
            ctx.check(service, kind + "_durable_topology", valid,
                      resource_name=resource, durable=item.get("durable"),
                      auto_delete=item.get("auto_delete"), exclusive=item.get("exclusive", False),
                      argument_keys=sorted(arguments), effective_policy_keys=sorted(effective),
                      arguments_sha256=digest(json.dumps(arguments, sort_keys=True)))
            ctx.check(service, kind + "_no_alternate_exchange",
                      not any(key in arguments or key in effective
                              for key in ("alternate-exchange", "alternate_exchange")))
            topology[kind] = {"name": resource, "durable": True, "auto_delete": False,
                              "exclusive": False, "arguments": arguments if not arguments else
                              {"keys": sorted(arguments), "sha256": digest(json.dumps(arguments, sort_keys=True))},
                              "effective_policy_keys": sorted(effective)}
        policies = []
        for policy_kind in ("policies", "operator-policies"):
            status, body = management("/api/" + policy_kind + "/" + encoded_vhost)
            ctx.check(service, policy_kind + "_readable", status == 200)
            policies.extend(json_body(body))
        applied = []
        no_ae = True
        for policy in policies:
            if policy.get("apply-to", "all") in ("all", "exchanges") and re.search(
                    policy.get("pattern", ""), exchange):
                definition = policy.get("definition", {})
                no_ae = no_ae and not any(key in definition for key in
                                         ("alternate-exchange", "alternate_exchange"))
                applied.append({"name_sha256": digest(policy.get("name", "")),
                                "definition_keys": sorted(definition),
                                "definition_sha256": digest(json.dumps(definition, sort_keys=True))})
        ctx.check(service, "no_policy_injected_alternate_exchange", no_ae,
                  applicable_policies=applied, policies_examined=len(policies))
        status, body = management("/api/bindings/" + encoded_vhost + "/e/" +
                                  urllib.parse.quote(exchange, safe="") + "/q/" +
                                  urllib.parse.quote(queue, safe=""))
        bindings = json_body(body) if status == 200 else []
        ctx.check(service, "declared_binding_exists", status == 200 and any(
            binding.get("routing_key") == routing_key and binding.get("arguments") == {}
            for binding in bindings), exchange=exchange, queue=queue, routing_key=routing_key,
            binding_arguments={})

        def queue_count() -> int:
            """查询本轮队列中的就绪消息数量，供最终可见性轮询使用。

            Returns:
                本次隔离队列当前可读取的就绪消息数。
            """
            return channel.queue_declare(queue=queue, passive=True).method.message_count

        if ctx.mode == "prepare":
            status, _ = management("/api/overview", wrong=True)
            ctx.check(service, "wrong_credentials_rejected", status == 401, http_status=status)
            channel.queue_unbind(queue=queue, exchange=exchange, routing_key=routing_key)
            negative = confirmed_publish(ctx, exchange, routing_key, ctx.token + "-unrouted")
            methods = [item["method"] for item in negative["events"]]
            ctx.check(service, "unbound_return_then_ack_same_attempt",
                      methods == ["Basic.Return", "Basic.Ack"] and queue_count() == 0,
                      protocol_events=negative["events"], target_queue_messages=queue_count(),
                      routing_outcome="unroutable")
            channel.queue_bind(queue=queue, exchange=exchange, routing_key=routing_key)
            restored = confirmed_publish(ctx, exchange, routing_key, ctx.token + "-restored")
            ctx.check(service, "restored_binding_routes", not restored["returned"] and queue_count() == 1)
            method, properties, actual = channel.basic_get(queue=queue, auto_ack=False)
            ctx.check(service, "restored_message_received", method is not None and actual == ctx.payload and
                      properties.message_id == restored["event_id"] and
                      (properties.headers or {}).get("publishAttemptId") == restored["attempt"],
                      sha256=digest(actual or b""), event_id=properties.message_id if properties else None)
            channel.basic_ack(delivery_tag=method.delivery_tag)
            ctx.check(service, "restored_message_manual_ack", queue_count() == 0)
            stable = confirmed_publish(ctx, exchange, routing_key, ctx.token + "-persistent")
            ctx.check(service, "persistent_message_queued", not stable["returned"] and queue_count() == 1,
                      messages=queue_count())
            ctx.mark_prepared(service, exchange=exchange, queue=queue, routing_key=routing_key,
                              vhost_sha256=digest(vhost), event_id=stable["event_id"],
                              publish_attempt_id=stable["attempt"], payload_sha256=digest(ctx.payload),
                              topology=topology)
            return

        fixture = ctx.require_prepared(service)
        count = queue_count()
        ctx.check(service, "restart_message_count", count == 1, messages=count)
        method, properties, actual = channel.basic_get(queue=queue, auto_ack=False)
        valid = (method is not None and actual == ctx.payload and properties.delivery_mode == 2 and
                 properties.message_id == fixture["event_id"] and
                 (properties.headers or {}).get("publishAttemptId") == fixture["publish_attempt_id"])
        ctx.check(service, "restart_message_integrity", valid, sha256=digest(actual or b""),
                  event_id=properties.message_id if properties else None)
        channel.basic_ack(delivery_tag=method.delivery_tag)
        ctx.check(service, "restart_message_manual_ack", queue_count() == 0,
                  delivery_tag=method.delivery_tag, auto_ack=False, messages=queue_count())
    finally:
        if connection.is_open:
            connection.close()
