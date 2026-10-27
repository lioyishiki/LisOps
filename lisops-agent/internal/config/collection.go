package config

import (
	"errors"
	"path/filepath"
	"regexp"
	"strings"
)

// Metrics 保存管理员显式登记的有限挂载与网卡映射，空映射不会枚举整台主机。
type Metrics struct {
	SpoolDirectory string    `json:"spoolDirectory"`
	Mounts         []Mount   `json:"mounts"`
	Networks       []Network `json:"networks"`
}

// Mount 将有限别名绑定到规范路径与系统设备身份，设备变更后拒绝继续采集。
type Mount struct {
	Alias          string `json:"alias"`
	Path           string `json:"path"`
	DeviceIdentity string `json:"deviceIdentity"`
}

// Network 只允许批准接口或明确的聚合集合，接口名不直接进入指标标签。
type Network struct {
	Alias               string            `json:"alias"`
	Interfaces          []string          `json:"interfaces"`
	InterfaceIdentities map[string]string `json:"interfaceIdentities"`
}

// LogSource 将 sourceId 绑定到一处自定义目录内的固定普通文件。
type LogSource struct {
	SourceID  string `json:"sourceId"`
	Directory string `json:"directory"`
	File      string `json:"file"`
}

var collectionAlias = regexp.MustCompile(`^[a-z][a-z0-9_]{0,63}$`)

// validateCollection 限制登记规模、相对文件名与根目录，拒绝自动全机日志采集。
func (configuration Config) validateCollection() error {
	if len(configuration.Metrics.Mounts) > 20 || len(configuration.Metrics.Networks) > 16 || len(configuration.LogSources) > 16 || 11+5*len(configuration.Metrics.Mounts)+6*len(configuration.Metrics.Networks) > 200 {
		return errors.New("COLLECTION_REGISTRY_LIMIT")
	}
	aliases := make(map[string]bool)
	for _, mount := range configuration.Metrics.Mounts {
		if !collectionAlias.MatchString(mount.Alias) || aliases["mount:"+mount.Alias] || !filepath.IsAbs(mount.Path) || mount.DeviceIdentity == "" {
			return errors.New("MOUNT_REGISTRY_INVALID")
		}
		aliases["mount:"+mount.Alias] = true
	}
	for _, network := range configuration.Metrics.Networks {
		if !collectionAlias.MatchString(network.Alias) || aliases["network:"+network.Alias] || len(network.Interfaces) == 0 || len(network.Interfaces) > 32 {
			return errors.New("NETWORK_REGISTRY_INVALID")
		}
		aliases["network:"+network.Alias] = true
		if len(network.InterfaceIdentities) != len(network.Interfaces) {
			return errors.New("NETWORK_REGISTRY_INVALID")
		}
		seenInterfaces := make(map[string]bool)
		for _, name := range network.Interfaces {
			if name == "" || len(name) > 128 || strings.ContainsAny(name, "/\\\r\n\x00") {
				return errors.New("NETWORK_REGISTRY_INVALID")
			}
			if seenInterfaces[name] || !validInterfaceIdentity(network.InterfaceIdentities[name]) {
				return errors.New("NETWORK_REGISTRY_INVALID")
			}
			seenInterfaces[name] = true
		}
	}
	for _, source := range configuration.LogSources {
		if !collectionAlias.MatchString(source.SourceID) || aliases["log:"+source.SourceID] || !safeLogDirectory(source.Directory) || !safeLogFile(source.File) {
			return errors.New("LOG_SOURCE_INVALID")
		}
		aliases["log:"+source.SourceID] = true
	}
	return nil
}

// validInterfaceIdentity 只接受管理员登记的小写六字节 MAC，未知身份不能自动绑定当前设备。
func validInterfaceIdentity(identity string) bool {
	matched, _ := regexp.MatchString(`^[0-9a-f]{2}(:[0-9a-f]{2}){5}$`, identity)
	return matched && identity != "00:00:00:00:00:00"
}

// safeLogDirectory 排除文件系统根和系统日志全集，管理员只能登记特定自定义目录。
func safeLogDirectory(directory string) bool {
	cleaned := filepath.Clean(directory)
	if !filepath.IsAbs(cleaned) || filepath.Dir(cleaned) == cleaned {
		return false
	}
	lower := strings.ToLower(filepath.ToSlash(cleaned))
	return lower != "/var/log" && lower != "/var" && !strings.Contains(lower, "/windows") && lower != "/proc" && lower != "/sys" && lower != "/etc"
}

// safeLogFile 仅允许目录中的单个固定文件，拒绝穿越、绝对路径和替代数据流。
func safeLogFile(name string) bool {
	return name != "" && name != "." && name != ".." && filepath.Base(name) == name && !strings.ContainsAny(name, "/\\:\x00\r\n")
}
