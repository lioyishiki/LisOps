package config

import (
	"crypto/x509"
	"errors"
)

// NetworkFailure 将 TLS 与网络错误映射为固定失败码，避免底层错误携带 URL 或其他敏感上下文。
//
// 可识别的证书错误映射为专用代码，其余情况返回通用网络失败；返回值始终非 nil。
func NetworkFailure(err error) error {
	var hostname x509.HostnameError
	if errors.As(err, &hostname) {
		return errors.New("TLS_HOSTNAME_MISMATCH")
	}
	var untrusted x509.UnknownAuthorityError
	if errors.As(err, &untrusted) {
		return errors.New("TLS_CA_UNTRUSTED")
	}
	var invalid x509.CertificateInvalidError
	if errors.As(err, &invalid) {
		if invalid.Reason == x509.Expired {
			return errors.New("TLS_CERTIFICATE_EXPIRED")
		}
		return errors.New("TLS_CERTIFICATE_INVALID")
	}
	return errors.New("TLS_OR_NETWORK_FAILED")
}
