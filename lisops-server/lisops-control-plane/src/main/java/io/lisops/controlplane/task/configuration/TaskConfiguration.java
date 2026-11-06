package io.lisops.controlplane.task.configuration;

import io.lisops.foundation.http.StrictRequestJson;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** 显式装配任务与定时业务共用的严格 HTTP 解码边界。 */
@Configuration(proxyBeanMethods=false)
@Import(StrictRequestJson.class)
public class TaskConfiguration {}
