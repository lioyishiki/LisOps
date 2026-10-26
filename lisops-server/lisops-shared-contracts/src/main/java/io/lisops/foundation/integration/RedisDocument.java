package io.lisops.foundation.integration;

/** 缓存边界支持的固定文档类型，由编解码器约束文本字节数与修订范围。 */
public record RedisDocument(String text, int revision) {}
