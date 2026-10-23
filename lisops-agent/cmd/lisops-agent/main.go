package main

import (
	"encoding/json"
	"log"
	"os"
	"runtime"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
)

func main() {
	identity := struct {
		Name            string `json:"name"`
		Version         string `json:"version"`
		GoVersion       string `json:"goVersion"`
		ProtocolVersion int    `json:"protocolVersion"`
		SchemaSHA256    string `json:"schemaSha256"`
		Transport       string `json:"transport"`
	}{"lisops-agent", "0.1.0", runtime.Version(), protocol.Version, protocol.SchemaSHA256, "NOT_IMPLEMENTED"}
	if err := json.NewEncoder(os.Stdout).Encode(identity); err != nil {
		log.Fatal(err)
	}
}
