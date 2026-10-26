package config

import (
	"crypto/x509"
	"errors"
)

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
