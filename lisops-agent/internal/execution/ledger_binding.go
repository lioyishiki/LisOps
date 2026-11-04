package execution

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/securefile"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/strictjson"
)

// bind 防止身份文件被替换后将历史执行结果转交给另一个主机或恢复代际。
func (ledger *Ledger) bind(binding Binding) error {
	path := filepath.Join(ledger.directory, "binding.json")
	encoded, err := securefile.Read(path, 4096)
	if errors.Is(err, os.ErrNotExist) {
		if len(ledger.records) != 0 {
			return errors.New("EXECUTION_LEDGER_BINDING_MISSING")
		}
		encoded, err = json.Marshal(binding)
		if err != nil {
			return err
		}
		return securefile.Replace(path, encoded)
	}
	var stored Binding
	if err != nil || strictjson.Decode(encoded, &stored) != nil || stored != binding {
		return errors.New("EXECUTION_LEDGER_BINDING_MISMATCH")
	}
	return nil
}
