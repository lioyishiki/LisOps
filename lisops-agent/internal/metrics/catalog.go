// Package metrics 采集受控主机指标，并维护可重传的稳定点身份。
package metrics

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"math"
	"regexp"
	"sort"
	"strconv"
	"strings"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
)

// Definition 定义唯一版本化指标名、单位、类型和批准的维度。
type Definition struct {
	Name      string `json:"name"`
	Unit      string `json:"unit"`
	Kind      string `json:"kind"`
	Dimension string `json:"dimension"`
}

// Point 保存跨连接和重启保持不变的逻辑指标点；年龄仅随发送重算。
type Point struct {
	SampleID     string            `json:"sampleId"`
	Metric       string            `json:"metric"`
	Dimensions   map[string]string `json:"dimensions"`
	CollectedAt  int64             `json:"collectedAt"`
	Value        *float64          `json:"value"`
	SampleAgeMs  int64             `json:"sampleAgeMs"`
	Availability string            `json:"availability"`
	Reason       *string           `json:"reason"`
	HostID       string            `json:"-"`
	AgentID      string            `json:"-"`
}

// Observation 是采集器尚未绑定主机身份的有限值或明确缺失说明。
type Observation struct {
	Metric    string
	Dimension string
	Alias     string
	Value     *float64
	Quality   string
}

var definitions = buildCatalog()
var dimensionAlias = regexp.MustCompile(`^[a-z][a-z0-9_]{0,63}$`)

// Catalog 返回冻结目录的副本，调用方不能修改共享定义。
func Catalog() []Definition {
	catalog := make([]Definition, 0, len(definitions))
	for _, definition := range definitions {
		catalog = append(catalog, definition)
	}
	sort.Slice(catalog, func(i, j int) bool { return catalog[i].Name < catalog[j].Name })
	return catalog
}

// buildCatalog 以有限语义清单建立 v1 指标目录，单位不能成为时序标签。
func buildCatalog() map[string]Definition {
	catalog := make(map[string]Definition)
	groups := []struct {
		prefix, dimension string
		entries           []string
	}{
		{"cpu", "", []string{"utilization_percent:percent", "load1:count", "load5:count", "load15:count", "logical_cores:count"}},
		{"memory", "", []string{"total_bytes:bytes", "used_bytes:bytes", "available_bytes:bytes", "utilization_percent:percent", "swap_used_bytes:bytes"}},
		{"disk", "mount", []string{"total_bytes:bytes", "used_bytes:bytes", "available_bytes:bytes", "utilization_percent:percent", "inode_utilization_percent:percent"}},
		{"network", "device", []string{"receive_bytes_total:bytes", "transmit_bytes_total:bytes", "receive_errors_total:count", "transmit_errors_total:count", "receive_bytes_per_second:bytes_per_second", "transmit_bytes_per_second:bytes_per_second"}},
		{"", "", []string{"uptime_seconds:seconds"}},
	}
	for _, group := range groups {
		for _, entry := range group.entries {
			parts := strings.Split(entry, ":")
			name := "lisops_host_" + parts[0] + "_v1"
			if group.prefix != "" {
				name = "lisops_host_" + group.prefix + "_" + parts[0] + "_v1"
			}
			kind := "gauge"
			if strings.HasSuffix(parts[0], "_total") {
				kind = "counter"
			}
			catalog[name] = Definition{name, parts[1], kind, group.dimension}
		}
	}
	return catalog
}

// Bind 将真实观测绑定到受信任主机与探针，缺值不能伪造为零。
func Bind(observation Observation, identity map[string]string, collectedAt int64) (Point, error) {
	definition, known := definitions[observation.Metric]
	if !known {
		return Point{}, errors.New("METRIC_UNKNOWN")
	}
	dimensions := map[string]string{}
	if definition.Dimension != "" {
		dimensions[definition.Dimension] = observation.Alias
	}
	point := Point{Metric: definition.Name, Dimensions: dimensions, CollectedAt: collectedAt, Value: observation.Value, Availability: "AVAILABLE", HostID: identity["host_id"], AgentID: identity["agent_id"]}
	if observation.Value == nil {
		point.Availability = "UNAVAILABLE"
		reason := observation.Quality
		if reason == "" {
			reason = "UNAVAILABLE"
		}
		point.Reason = &reason
	}
	if err := point.Validate(); err != nil {
		return Point{}, err
	}
	digest := sha256.Sum256([]byte(point.Key()))
	digest[6] = digest[6]&0x0f | 0x50
	digest[8] = digest[8]&0x3f | 0x80
	encoded := hex.EncodeToString(digest[:16])
	point.SampleID = encoded[:8] + "-" + encoded[8:12] + "-" + encoded[12:16] + "-" + encoded[16:20] + "-" + encoded[20:]
	return point, nil
}

// Key 编码已通过 Validate 的规范身份，按 UTF-8 键序追加整数毫秒；传输代次和 sampleId 不影响点身份。
func (point Point) Key() string {
	labels := map[string]string{"__name__": point.Metric, "host_id": point.HostID, "agent_id": point.AgentID}
	for name, alias := range point.Dimensions {
		labels[name] = alias
	}
	encoded, _ := json.Marshal(labels)
	return string(encoded) + "\n" + strconv.FormatInt(point.CollectedAt, 10)
}

// Validate 拒绝目录外名称、单位、标签及非有限数值，保持每点最小身份。
func (point Point) Validate() error {
	definition, known := definitions[point.Metric]
	if !known || point.CollectedAt <= 0 || point.SampleAgeMs < 0 || point.SampleAgeMs > 86400000 {
		return errors.New("METRIC_INVALID")
	}
	if !protocol.ValidEntityID(point.HostID) || !protocol.ValidEntityID(point.AgentID) || (point.SampleID != "" && !protocol.ValidUUID(point.SampleID)) {
		return errors.New("METRIC_IDENTITY_INVALID")
	}
	if point.Availability == "AVAILABLE" {
		if point.Value == nil || math.IsNaN(*point.Value) || math.IsInf(*point.Value, 0) || *point.Value < 0 || (definition.Unit == "percent" && *point.Value > 100) || point.Reason != nil {
			return errors.New("METRIC_INVALID")
		}
	} else if point.Availability != "UNAVAILABLE" || point.Value != nil || point.Reason == nil || *point.Reason == "" {
		return errors.New("METRIC_INVALID")
	}
	expected := 0
	if definition.Dimension != "" {
		expected++
	}
	if len(point.Dimensions) != expected {
		return errors.New("METRIC_LABEL_REJECTED")
	}
	for name, label := range point.Dimensions {
		if name != definition.Dimension || !dimensionAlias.MatchString(label) {
			return errors.New("METRIC_LABEL_REJECTED")
		}
	}
	return nil
}

// Gauge 构造有限观测，供平台适配器保留明确的缺失而非默认零。
func Gauge(semantic string, number float64) Observation {
	return Observation{Metric: "lisops_host_" + semantic + "_v1", Value: &number}
}

// Missing 构造不会写入数值通道的缺失观测，质量原因由采集状态单独报告。
func Missing(semantic, reason string) Observation {
	return Observation{Metric: "lisops_host_" + semantic + "_v1", Quality: reason}
}
