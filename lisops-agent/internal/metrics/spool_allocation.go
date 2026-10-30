package metrics

import (
	"errors"
	"os"
	"path/filepath"
)

// reservedCharge 同时预留文件系统分配单元和每文件四 KiB 元数据预算。
func (spool *Spool) reservedCharge(size int) int {
	return ((size+spool.allocationUnit-1)/spool.allocationUnit)*spool.allocationUnit + 4096
}

// fileCharge 按实际 allocation 与保守预留中较大者计账，未知分配不能当成零。
func (spool *Spool) fileCharge(path string, size int) (int, error) {
	allocated, err := fileAllocatedBytes(path)
	if err != nil || allocated < 0 {
		return 0, errors.New("SPOOL_ALLOCATION_UNAVAILABLE")
	}
	reserved := spool.reservedCharge(size)
	if allocated+4096 > int64(reserved) {
		return int(allocated) + 4096, nil
	}
	return reserved, nil
}

// Budget 保存逻辑字节、操作系统已分配字节和含元数据余量的独立账本。
type Budget struct {
	LogicalBytes                      int64 `json:"logicalBytes"`
	AllocatedBytes                    int64 `json:"allocatedBytes"`
	ChargedPointBytes                 int   `json:"chargedPointBytes"`
	ChargedSummaryBytes               int   `json:"chargedSummaryBytes"`
	AllocationUnit                    int   `json:"allocationUnit"`
	Files                             int   `json:"files"`
	LimitBytes                        int   `json:"limitBytes"`
	SummaryLimitBytes                 int   `json:"summaryLimitBytes"`
	TemporaryAndDirectoryReserveBytes int   `json:"temporaryAndDirectoryReserveBytes"`
}

// Budget 扫描本缓冲目录的真实文件分配用于诊断，不能在心跳循环调用。
func (spool *Spool) Budget() (Budget, error) {
	spool.lock.Lock()
	defer spool.lock.Unlock()
	budget := Budget{ChargedPointBytes: spool.pointBytes, ChargedSummaryBytes: spool.lossBytes, AllocationUnit: spool.allocationUnit, LimitBytes: spoolLimit, SummaryLimitBytes: summaryLimit, TemporaryAndDirectoryReserveBytes: 2 * 262144}
	entries, err := os.ReadDir(spool.directory)
	if err != nil {
		return budget, err
	}
	for _, entry := range entries {
		metadata, err := entry.Info()
		if err != nil {
			return budget, err
		}
		allocated, err := fileAllocatedBytes(filepath.Join(spool.directory, entry.Name()))
		if err != nil {
			return budget, err
		}
		budget.LogicalBytes += metadata.Size()
		budget.AllocatedBytes += allocated
		budget.Files++
	}
	directoryBytes, err := fileAllocatedBytes(spool.directory)
	if err != nil {
		return budget, err
	}
	budget.AllocatedBytes += directoryBytes
	return budget, nil
}
