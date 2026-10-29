package metrics

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/securefile"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/strictjson"
)

const spoolLimit = 20 * 1024 * 1024
const summaryLimit = 1024 * 1024
const pointLimit = spoolLimit - summaryLimit - 2*protocol.MaxFrameBytes
const pointRetention = 10 * time.Minute

// LossPoint 仅记录精确点身份摘要，不保存或重建被丢弃指标值。
type LossPoint struct {
	SampleID     string `json:"sampleId"`
	PointKeyHash string `json:"pointKeyHash"`
}

// LossSummary 记录与指标存储结果正交的本地丢弃事实，不能充当指标成功回执。
type LossSummary struct {
	SpoolGeneration     string      `json:"spoolGeneration"`
	LossSeq             uint64      `json:"lossSeq"`
	Points              []LossPoint `json:"points"`
	Count               int         `json:"count"`
	Reason              string      `json:"reason"`
	From                int64       `json:"from"`
	To                  int64       `json:"to"`
	SummaryIncomplete   bool        `json:"summaryIncomplete"`
	MissingSummaryCount uint64      `json:"missingSummaryCount"`
}

// spoolState 的代际只在真正重建缓冲时创建，序号随重启继续递增。
type spoolState struct {
	HostID           string `json:"hostId"`
	AgentID          string `json:"agentId"`
	Generation       string `json:"generation"`
	LossSeq          uint64 `json:"lossSeq"`
	MissingSummaries uint64 `json:"missingSummaries"`
	ReportedMissing  uint64 `json:"reportedMissing"`
}

// Bind 固定缓冲所属可信身份，身份替换不能把旧点改绑到新的探针标签。
func (spool *Spool) Bind(hostID, agentID string) error {
	if !protocol.ValidEntityID(hostID) || !protocol.ValidEntityID(agentID) {
		return errors.New("SPOOL_IDENTITY_INVALID")
	}
	spool.lock.Lock()
	defer spool.lock.Unlock()
	if spool.state.HostID != "" && (spool.state.HostID != hostID || spool.state.AgentID != agentID) {
		return errors.New("SPOOL_IDENTITY_MISMATCH")
	}
	for _, record := range spool.points {
		if record.HostID != hostID || record.AgentID != agentID {
			return errors.New("SPOOL_IDENTITY_MISMATCH")
		}
	}
	spool.state.HostID, spool.state.AgentID = hostID, agentID
	return spool.persistState()
}

// storedPoint 将传输点与本地可信绑定及持久年龄起点一起保存。
type storedPoint struct {
	Point      Point     `json:"point"`
	HostID     string    `json:"hostId"`
	AgentID    string    `json:"agentId"`
	EnqueuedAt time.Time `json:"enqueuedAt"`
	Clock      ageStamp  `json:"clock"`
}

// storedSummary 单独保存丢弃时刻，指标采样时钟偏差不能延长摘要二十四小时保留。
type storedSummary struct {
	Summary     LossSummary `json:"summary"`
	DiscardedAt time.Time   `json:"discardedAt"`
	Clock       ageStamp    `json:"clock"`
}

// Spool 以独立受保护原子文件持久化有限点队列，确认之前不会删除 payload。
type Spool struct {
	lock           sync.Mutex
	directory      string
	state          spoolState
	points         map[string]storedPoint
	losses         map[uint64]LossSummary
	lossCreated    map[uint64]ageStamp
	pointBytes     int
	lossBytes      int
	allocationUnit int
	clock          func() (ageStamp, error)
}

// OpenSpool 恢复有界磁盘队列；损坏、超限或不安全目录均明确拒绝启动。
func OpenSpool(directory string) (*Spool, error) {
	if err := os.MkdirAll(directory, 0700); err != nil {
		return nil, errors.New("SPOOL_DIRECTORY_UNAVAILABLE")
	}
	metadata, err := os.Lstat(directory)
	if err != nil || !metadata.IsDir() || metadata.Mode()&os.ModeSymlink != 0 {
		return nil, errors.New("SPOOL_DIRECTORY_UNSAFE")
	}
	spool := &Spool{directory: directory, points: make(map[string]storedPoint), losses: make(map[uint64]LossSummary), lossCreated: make(map[uint64]ageStamp), clock: readAgeClock}
	spool.allocationUnit, err = filesystemAllocationUnit(directory)
	if err != nil {
		return nil, errors.New("SPOOL_ALLOCATION_UNAVAILABLE")
	}
	encoded, err := securefile.Read(filepath.Join(directory, "state.json"), 4096)
	if errors.Is(err, os.ErrNotExist) {
		generation, entropyErr := protocol.NewMessageID()
		if entropyErr != nil {
			return nil, entropyErr
		}
		spool.state.Generation = generation[:8] + "-" + generation[8:12] + "-" + generation[12:16] + "-" + generation[16:20] + "-" + generation[20:]
		if err := spool.persistState(); err != nil {
			return nil, err
		}
	} else if err != nil || strictjson.Decode(encoded, &spool.state) != nil || !protocol.ValidUUID(spool.state.Generation) || spool.state.LossSeq > protocol.MaxSafeInteger || spool.state.MissingSummaries > protocol.MaxSafeInteger || spool.state.ReportedMissing > spool.state.MissingSummaries {
		return nil, errors.New("SPOOL_STATE_INVALID")
	}
	if (spool.state.HostID != "" || spool.state.AgentID != "") && (!protocol.ValidEntityID(spool.state.HostID) || !protocol.ValidEntityID(spool.state.AgentID)) {
		return nil, errors.New("SPOOL_STATE_INVALID")
	}
	if err := spool.restore(); err != nil {
		return nil, err
	}
	budget, budgetErr := spool.Budget()
	if budgetErr != nil {
		return nil, budgetErr
	}
	if budget.AllocatedBytes > spoolLimit || budget.LogicalBytes > spoolLimit {
		return nil, errors.New("SPOOL_CAPACITY_INVALID")
	}
	return spool, nil
}

// restore 仅读取受控扩展名的有限普通文件，遗留原子临时文件也计入总磁盘预算。
func (spool *Spool) restore() error {
	entries, err := os.ReadDir(spool.directory)
	if err != nil {
		return err
	}
	if len(entries) > 100000 {
		return errors.New("SPOOL_ENTRY_LIMIT")
	}
	totalBytes := int64(0)
	for _, entry := range entries {
		metadata, err := entry.Info()
		if err != nil {
			return err
		}
		if entry.Name() == "state.json" {
			totalBytes += metadata.Size()
			continue
		}
		if temporary, err := securefile.RemoveTemporary(spool.directory, entry.Name()); temporary {
			if err != nil {
				return err
			}
			continue
		}
		if entry.IsDir() || metadata.Mode()&os.ModeSymlink != 0 {
			return errors.New("SPOOL_ENTRY_UNSAFE")
		}
		totalBytes += metadata.Size()
		if err := spool.restoreEntry(entry.Name(), int(metadata.Size())); err != nil {
			return err
		}
	}
	if totalBytes > spoolLimit || spool.pointBytes > pointLimit || spool.lossBytes > summaryLimit {
		return errors.New("SPOOL_CAPACITY_INVALID")
	}
	return nil
}

// restoreEntry 恢复严格类型记录，拒绝身份或内容损坏造成的静默数据丢失。
func (spool *Spool) restoreEntry(name string, size int) error {
	charged, allocationErr := spool.fileCharge(filepath.Join(spool.directory, name), size)
	if allocationErr != nil {
		return allocationErr
	}
	encoded, err := securefile.Read(filepath.Join(spool.directory, name), 16384)
	if err != nil {
		return errors.New("SPOOL_ENTRY_UNREADABLE")
	}
	if strings.HasSuffix(name, ".point.json") {
		return spool.restorePoint(name, encoded, charged)
	}
	if strings.HasSuffix(name, ".loss.json") {
		return spool.restoreSummary(name, encoded, charged)
	}
	return errors.New("SPOOL_ENTRY_UNKNOWN")
}

// restorePoint 单独恢复真实点绑定与字节账，文件名必须与稳定样本标识一致。
func (spool *Spool) restorePoint(name string, encoded []byte, charged int) error {
	var record storedPoint
	if strictjson.Decode(encoded, &record) != nil {
		return errors.New("SPOOL_POINT_INVALID")
	}
	record.Point.HostID, record.Point.AgentID = record.HostID, record.AgentID
	if record.Point.Validate() != nil || record.Point.SampleID == "" || name != record.Point.SampleID+".point.json" || record.EnqueuedAt.IsZero() {
		return errors.New("SPOOL_POINT_INVALID")
	}
	spool.points[record.Point.SampleID] = record
	spool.pointBytes += charged
	return nil
}

// restoreSummary 单独恢复有限无值摘要，禁止伪文件名覆盖另一个持久序号。
func (spool *Spool) restoreSummary(name string, encoded []byte, charged int) error {
	var record storedSummary
	if strictjson.Decode(encoded, &record) != nil {
		return errors.New("SPOOL_SUMMARY_INVALID")
	}
	summary := record.Summary
	if summary.SpoolGeneration != spool.state.Generation || summary.LossSeq == 0 || summary.LossSeq > protocol.MaxSafeInteger || name != fmtSequence(summary.LossSeq)+".loss.json" || summary.Count != len(summary.Points) || record.DiscardedAt.IsZero() {
		return errors.New("SPOOL_SUMMARY_INVALID")
	}
	spool.losses[summary.LossSeq] = summary
	spool.lossCreated[summary.LossSeq] = record.Clock
	spool.lossBytes += charged
	if summary.LossSeq > spool.state.LossSeq {
		spool.state.LossSeq = summary.LossSeq
	}
	return nil
}

// Enqueue 在刷盘成功后才接收一轮采样，容量不足按最旧点逐点记录丢弃。
func (spool *Spool) Enqueue(points []Point, now time.Time) error {
	spool.lock.Lock()
	defer spool.lock.Unlock()
	if err := spool.expire(now); err != nil {
		return err
	}
	clock, err := spool.clock()
	if err != nil {
		return err
	}
	for _, point := range points {
		if err := spool.enqueuePoint(storedPoint{Point: point, HostID: point.HostID, AgentID: point.AgentID, EnqueuedAt: now, Clock: clock}); err != nil {
			return err
		}
	}
	return nil
}

// enqueuePoint 校验幂等内容并预留容量，写盘和 allocation 核验全部完成后才发布内存记录。
func (spool *Spool) enqueuePoint(record storedPoint) error {
	point := record.Point
	if point.SampleID == "" {
		return errors.New("METRIC_IDENTITY_INVALID")
	}
	if err := point.Validate(); err != nil {
		return err
	}
	if existing, exists := spool.points[point.SampleID]; exists {
		if existing.Point.Key() != point.Key() || !sameNumber(existing.Point.Value, point.Value) || existing.Point.Availability != point.Availability {
			return errors.New("SPOOL_POINT_CONFLICT")
		}
		return nil
	}
	encoded, err := json.Marshal(record)
	if err != nil || len(encoded) > 16384 {
		return errors.New("SPOOL_POINT_TOO_LARGE")
	}
	for spool.pointBytes+spool.reservedCharge(len(encoded)) > pointLimit {
		if err := spool.discard(spool.orderedPoints()[0], "CAPACITY_EXCEEDED", record.EnqueuedAt); err != nil {
			return err
		}
	}
	charged, err := spool.writeCharged(filepath.Join(spool.directory, point.SampleID+".point.json"), encoded)
	if err != nil {
		return err
	}
	spool.points[point.SampleID] = record
	spool.pointBytes += charged
	return nil
}

// writeCharged 共用受保护原子写与真实 allocation 核算，写失败不发布内存成功状态。
func (spool *Spool) writeCharged(path string, encoded []byte) (int, error) {
	if securefile.Replace(path, encoded) != nil {
		return 0, errors.New("SPOOL_WRITE_FAILED")
	}
	charged, err := spool.fileCharge(path, len(encoded))
	if err != nil {
		return 0, err
	}
	if charged > spool.reservedCharge(len(encoded)) {
		return 0, errors.New("SPOOL_ALLOCATION_EXCEEDS_RESERVATION")
	}
	return charged, nil
}

// sameNumber 区分明确缺值与有限数值，同毫秒异值不得被本地队列静默覆盖。
func sameNumber(left, right *float64) bool {
	if left == nil || right == nil {
		return left == nil && right == nil
	}
	return *left == *right
}

// Pending 返回最旧优先的有限副本，年龄只在发出时重算，点身份和值保持不变。
func (spool *Spool) Pending(now time.Time) ([]Point, error) {
	spool.lock.Lock()
	defer spool.lock.Unlock()
	if err := spool.expire(now); err != nil {
		return nil, err
	}
	clock, err := spool.clock()
	if err != nil {
		return nil, err
	}
	points := make([]Point, 0, 200)
	for _, sampleID := range spool.orderedPoints() {
		record := spool.points[sampleID]
		point := record.Point
		elapsed, valid := elapsedAge(record.Clock, clock)
		if !valid {
			return nil, errors.New("SPOOL_CLOCK_CHANGED")
		}
		point.SampleAgeMs += elapsed.Milliseconds()
		points = append(points, point)
		if len(points) == 200 {
			break
		}
	}
	return points, nil
}

// Acknowledge 仅删除明确的成功、永久拒绝或不可用点，RETRY 始终保留。
func (spool *Spool) Acknowledge(sampleID, status string) error {
	if status != "STORED" && status != "REJECTED" && status != "UNAVAILABLE" {
		if status == "RETRY" {
			return nil
		}
		return errors.New("METRIC_ACK_INVALID")
	}
	spool.lock.Lock()
	defer spool.lock.Unlock()
	return spool.removePoint(sampleID)
}

// Summaries 返回最旧的单个摘要，避免摘要追赶挤占心跳与指标上传。
func (spool *Spool) Summaries(now time.Time) ([]LossSummary, error) {
	spool.lock.Lock()
	defer spool.lock.Unlock()
	if err := spool.expireSummaries(now); err != nil {
		return nil, err
	}
	sequences := spool.orderedLosses()
	if len(sequences) == 0 {
		if spool.state.MissingSummaries <= spool.state.ReportedMissing {
			return nil, nil
		}
		if err := spool.persistIncomplete(now); err != nil {
			return nil, err
		}
		sequences = spool.orderedLosses()
	}
	summary := spool.losses[sequences[0]]
	summary.SummaryIncomplete = spool.state.MissingSummaries > 0
	summary.MissingSummaryCount = spool.state.MissingSummaries
	return []LossSummary{summary}, nil
}

// AcknowledgeSummary 的回执仅确认摘要接收，绝不影响任何指标点。
func (spool *Spool) AcknowledgeSummary(generation string, sequence uint64) error {
	spool.lock.Lock()
	defer spool.lock.Unlock()
	if generation != spool.state.Generation {
		return errors.New("SUMMARY_GENERATION_MISMATCH")
	}
	if summary, exists := spool.losses[sequence]; exists && summary.Reason == "SUMMARY_INCOMPLETE" {
		spool.state.ReportedMissing = summary.MissingSummaryCount
		if err := spool.persistState(); err != nil {
			return err
		}
	}
	return spool.removeSummary(sequence)
}

// persistIncomplete 在没有待发点摘要时主动报告摘要自身缺失，空范围不能终结任何指标。
func (spool *Spool) persistIncomplete(now time.Time) error {
	if spool.state.LossSeq >= protocol.MaxSafeInteger {
		return errors.New("SUMMARY_SEQUENCE_EXHAUSTED")
	}
	spool.state.LossSeq++
	summary := LossSummary{SpoolGeneration: spool.state.Generation, LossSeq: spool.state.LossSeq, Points: []LossPoint{}, Count: 0, Reason: "SUMMARY_INCOMPLETE", From: now.UnixMilli(), To: now.UnixMilli(), SummaryIncomplete: true, MissingSummaryCount: spool.state.MissingSummaries}
	return spool.persistSummary(summary, now)
}

// orderedPoints 按采集时间和稳定标识排序，使重启后的补传顺序可复现。
func (spool *Spool) orderedPoints() []string {
	identifiers := make([]string, 0, len(spool.points))
	for sampleID := range spool.points {
		identifiers = append(identifiers, sampleID)
	}
	sort.Slice(identifiers, func(i, j int) bool {
		left, right := spool.points[identifiers[i]].Point, spool.points[identifiers[j]].Point
		if left.CollectedAt == right.CollectedAt {
			return identifiers[i] < identifiers[j]
		}
		return left.CollectedAt < right.CollectedAt
	})
	return identifiers
}

// orderedLosses 按持久单调序号排序，重传不会新建丢弃事件。
func (spool *Spool) orderedLosses() []uint64 {
	sequences := make([]uint64, 0, len(spool.losses))
	for sequence := range spool.losses {
		sequences = append(sequences, sequence)
	}
	sort.Slice(sequences, func(i, j int) bool { return sequences[i] < sequences[j] })
	return sequences
}

// expire 在十分钟边界丢弃 payload，二十四小时摘要与指标保留分别计账。
func (spool *Spool) expire(now time.Time) error {
	clock, err := spool.clock()
	if err != nil {
		return err
	}
	for _, sampleID := range spool.orderedPoints() {
		record := spool.points[sampleID]
		elapsed, valid := elapsedAge(record.Clock, clock)
		if !valid || elapsed+time.Duration(record.Point.SampleAgeMs)*time.Millisecond >= pointRetention {
			if err := spool.discard(sampleID, "TTL_EXPIRED", now); err != nil {
				return err
			}
		}
	}
	return spool.expireSummaries(now)
}

// discard 先持久记录精确身份线索再删除 payload，崩溃重传可能与本地discard重叠。
func (spool *Spool) discard(sampleID, reason string, now time.Time) error {
	record := spool.points[sampleID]
	digest := sha256.Sum256([]byte(record.Point.Key()))
	if spool.state.LossSeq >= protocol.MaxSafeInteger {
		return errors.New("SUMMARY_SEQUENCE_EXHAUSTED")
	}
	spool.state.LossSeq++
	summary := LossSummary{SpoolGeneration: spool.state.Generation, LossSeq: spool.state.LossSeq, Points: []LossPoint{{sampleID, hex.EncodeToString(digest[:])}}, Count: 1, Reason: reason, From: record.Point.CollectedAt, To: record.Point.CollectedAt}
	if err := spool.persistSummary(summary, now); err != nil {
		return err
	}
	return spool.removePoint(sampleID)
}

// persistSummary 统一精确丢弃与未知损失标记的容量、时钟和受保护持久化流程。
func (spool *Spool) persistSummary(summary LossSummary, now time.Time) error {
	clock, err := spool.clock()
	if err != nil {
		return err
	}
	encoded, err := json.Marshal(storedSummary{Summary: summary, DiscardedAt: now, Clock: clock})
	if err != nil {
		return err
	}
	if err := spool.ensureSummarySpace(len(encoded)); err != nil {
		return err
	}
	if err := spool.persistState(); err != nil {
		return err
	}
	charged, err := spool.writeCharged(spool.lossPath(summary.LossSeq), encoded)
	if err != nil {
		return err
	}
	spool.losses[summary.LossSeq] = summary
	spool.lossCreated[summary.LossSeq] = clock
	spool.lossBytes += charged
	return nil
}

// ensureSummarySpace 淘汰前先持久标记未知损失，崩溃不能把摘要缺失静默遗忘。
func (spool *Spool) ensureSummarySpace(size int) error {
	for spool.lossBytes+spool.reservedCharge(size) > summaryLimit-2*spool.allocationUnit-8192 {
		sequences := spool.orderedLosses()
		if len(sequences) == 0 {
			return errors.New("SUMMARY_CAPACITY_INVALID")
		}
		spool.countMissingSummary()
		if err := spool.persistState(); err != nil {
			return err
		}
		if err := spool.removeSummary(sequences[0]); err != nil {
			return err
		}
	}
	return nil
}

// expireSummaries 在二十四小时恰界淘汰摘要并持久标记可见性不完整。
func (spool *Spool) expireSummaries(now time.Time) error {
	clock, err := spool.clock()
	if err != nil {
		return err
	}
	changed := false
	for _, sequence := range spool.orderedLosses() {
		elapsed, valid := elapsedAge(spool.lossCreated[sequence], clock)
		if !valid || elapsed >= 24*time.Hour {
			spool.countMissingSummary()
			if err := spool.persistState(); err != nil {
				return err
			}
			if err := spool.removeSummary(sequence); err != nil {
				return err
			}
			changed = true
		}
	}
	if changed {
		return spool.persistState()
	}
	return nil
}

// countMissingSummary 使用饱和计数保持摘要自身溢出的状态有界。
func (spool *Spool) countMissingSummary() {
	if spool.state.MissingSummaries < protocol.MaxSafeInteger {
		spool.state.MissingSummaries++
	}
}

// removePoint 只在文件删除成功后更新内存和字节账。
func (spool *Spool) removePoint(sampleID string) error {
	if _, exists := spool.points[sampleID]; !exists {
		return nil
	}
	path := filepath.Join(spool.directory, sampleID+".point.json")
	metadata, err := os.Stat(path)
	if err != nil {
		return errors.New("SPOOL_DELETE_FAILED")
	}
	charged, allocationErr := spool.fileCharge(path, int(metadata.Size()))
	if allocationErr != nil {
		return allocationErr
	}
	if err := os.Remove(path); err != nil {
		return errors.New("SPOOL_DELETE_FAILED")
	}
	spool.pointBytes -= charged
	delete(spool.points, sampleID)
	return nil
}

// removeSummary 删除的只是摘要，指标终态只由逐点回执决定。
func (spool *Spool) removeSummary(sequence uint64) error {
	if _, exists := spool.losses[sequence]; !exists {
		return nil
	}
	path := spool.lossPath(sequence)
	metadata, err := os.Stat(path)
	if err != nil {
		return err
	}
	charged, allocationErr := spool.fileCharge(path, int(metadata.Size()))
	if allocationErr != nil {
		return allocationErr
	}
	if err := os.Remove(path); err != nil {
		return err
	}
	spool.lossBytes -= charged
	delete(spool.losses, sequence)
	delete(spool.lossCreated, sequence)
	return nil
}

// persistState 原子保存代际及单调序号，不持久化任何凭据。
func (spool *Spool) persistState() error {
	encoded, err := json.Marshal(spool.state)
	if err != nil {
		return err
	}
	return securefile.Replace(filepath.Join(spool.directory, "state.json"), encoded)
}

// lossPath 将内部单调整数编码为固定安全文件名。
func (spool *Spool) lossPath(sequence uint64) string {
	return filepath.Join(spool.directory, fmtSequence(sequence)+".loss.json")
}

// fmtSequence 以十进制安全数字格式生成摘要文件名。
func fmtSequence(sequence uint64) string { return strconv.FormatUint(sequence, 10) }
