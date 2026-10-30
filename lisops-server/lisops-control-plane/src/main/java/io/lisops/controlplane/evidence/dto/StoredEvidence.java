package io.lisops.controlplane.evidence.dto;

/**
 * 在归档、索引和清理之间传递对象定位；服务器对象键不作为公开 API 返回。
 *
 * @param metadata 公开引用元数据
 * @param objectKey 服务器对象键
 */
public record StoredEvidence(EvidenceTypes.Metadata metadata, String objectKey) {}
