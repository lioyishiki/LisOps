package io.lisops.foundation.integration;

/**
 * 缓存边界支持的固定文档类型，由编解码器约束文本字节数与修订范围。
 *
 * @param text 缓存文档正文，允许空串但不允许 null，UTF-8 长度最多 8192 字节
 * @param revision 文档修订号或可信恢复账本修订序号
 */
public record RedisDocument(String text, int revision) {}
