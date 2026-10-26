package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"log/slog"
	"os"
	"os/signal"
	"path/filepath"
	"sync"
	"syscall"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/agent"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/connection"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/strictjson"
)

type manifest struct {
	AgentConfigFiles []string `json:"agentConfigFiles"`
}

type options struct {
	manifest string
	profile  string
	duration time.Duration
}

type simulation struct {
	clients  []*connection.Client
	profile  string
	workers  sync.WaitGroup
	failures chan error
	encoder  *json.Encoder
}

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stderr, nil))
	if err := run(logger); err != nil {
		logger.Error("simulator failed", "code", err.Error())
		os.Exit(1)
	}
}

func run(logger *slog.Logger) error {
	requested := parseOptions()
	if requested.profile != "baseline" && requested.profile != "stress-1hz" {
		return errors.New("SIMULATOR_PROFILE_INVALID")
	}
	if requested.duration <= 0 {
		requested.duration = 30 * time.Minute
		if requested.profile == "stress-1hz" {
			requested.duration = 10 * time.Minute
		}
	}
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	clients, err := prepareClients(ctx, requested.manifest, logger)
	if err != nil {
		return err
	}
	defer closeClients(clients)
	ctx, end := context.WithTimeout(ctx, requested.duration)
	defer end()
	return runClients(ctx, clients, requested)
}

func parseOptions() options {
	manifestPath := flag.String("configs", "", "JSON manifest with protected agent config file paths")
	profile := flag.String("profile", "baseline", "baseline (10s) or stress-1hz (1s simulator only)")
	duration := flag.Duration("duration", 0, "duration; defaults30m baseline/10m stress")
	flag.Parse()
	return options{manifest: *manifestPath, profile: *profile, duration: *duration}
}

func prepareClients(ctx context.Context, manifestPath string, logger *slog.Logger) ([]*connection.Client, error) {
	paths, err := configPaths(manifestPath)
	if err != nil {
		return nil, err
	}
	clients := make([]*connection.Client, 0, 10)
	for _, path := range paths {
		configuration, err := config.Load(path)
		if err != nil {
			closeClients(clients)
			return nil, err
		}
		client, err := agent.NewClient(ctx, configuration, logger)
		if err != nil {
			closeClients(clients)
			return nil, err
		}
		clients = append(clients, client)
	}
	if err := distinctIdentities(clients); err != nil {
		closeClients(clients)
		return nil, err
	}
	return clients, nil
}

func configPaths(manifestPath string) ([]string, error) {
	encoded, err := os.ReadFile(manifestPath)
	var requested manifest
	if err != nil || len(encoded) > 65536 || strictjson.Decode(encoded, &requested) != nil || len(requested.AgentConfigFiles) != 10 {
		return nil, errors.New("SIMULATOR_REQUIRES_TEN_CONFIGS")
	}
	for index, path := range requested.AgentConfigFiles {
		if !filepath.IsAbs(path) {
			requested.AgentConfigFiles[index] = filepath.Join(filepath.Dir(manifestPath), path)
		}
	}
	return requested.AgentConfigFiles, nil
}

func distinctIdentities(clients []*connection.Client) error {
	identities := make(map[string]bool)
	for _, client := range clients {
		if identities[client.Identity.AgentID] {
			return errors.New("SIMULATOR_IDENTITIES_MUST_BE_DISTINCT")
		}
		identities[client.Identity.AgentID] = true
	}
	return nil
}

func closeClients(clients []*connection.Client) {
	for _, client := range clients {
		client.HTTPClient.CloseIdleConnections()
	}
}

func runClients(ctx context.Context, clients []*connection.Client, requested options) error {
	ctx, cancel := context.WithCancel(ctx)
	run := simulation{clients: clients, profile: requested.profile, failures: make(chan error, len(clients)), encoder: json.NewEncoder(os.Stdout)}
	defer func() { cancel(); run.workers.Wait() }()
	run.start(ctx)
	return run.collect(ctx)
}

func (run *simulation) start(ctx context.Context) {
	for _, client := range run.clients {
		run.workers.Go(func() {
			if run.profile == "stress-1hz" {
				run.failures <- client.RunStress(ctx)
			} else {
				run.failures <- client.Run(ctx)
			}
		})
	}
}

func (run *simulation) collect(ctx context.Context) error {
	ticker := time.NewTicker(5 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return run.stop()
		case <-ticker.C:
			if err := run.encoder.Encode(snapshot(run.clients, run.profile, "running")); err != nil {
				return err
			}
		}
	}
}

func (run *simulation) stop() error {
	run.workers.Wait()
	close(run.failures)
	for err := range run.failures {
		if err != nil {
			return err
		}
	}
	closeClients(run.clients)
	return run.encoder.Encode(snapshot(run.clients, run.profile, "stopped"))
}

func snapshot(clients []*connection.Client, profile, state string) any {
	counts := make([]connection.Snapshot, 0, len(clients))
	for _, client := range clients {
		counts = append(counts, client.Statistics.Snapshot())
	}
	return struct {
		Time    string                `json:"time"`
		Profile string                `json:"profile"`
		State   string                `json:"state"`
		Agents  []connection.Snapshot `json:"agents"`
	}{time.Now().UTC().Format(time.RFC3339Nano), profile, state, counts}
}
