#!/usr/bin/env bash
# Linux 探针基线入口：运行真实探针与十身份模拟器，采集进程资源并释放自有进程。
set -euo pipefail

if [[ $# -lt 5 || $# -gt 7 || "$(uname -s)" != Linux ]]; then
  echo 'usage: baseline-linux.sh AGENT_BIN SIMULATOR_BIN REAL_CONFIG SIMULATOR_MANIFEST OUTPUT_DIR [baseline|stress-1hz] [DURATION_SECONDS]' >&2
  exit 2
fi
agent_bin=$1
simulator_bin=$2
real_config=$3
simulator_manifest=$4
output_dir=$5
profile=${6:-baseline}
duration_seconds=${7:-}
case "$profile" in
  baseline) duration_seconds=${duration_seconds:-1800} ;;
  stress-1hz) duration_seconds=${duration_seconds:-600} ;;
  *) echo 'profile must be baseline or stress-1hz' >&2; exit 2 ;;
esac
[[ "$duration_seconds" =~ ^[1-9][0-9]*$ ]] || { echo 'duration must be positive integer seconds' >&2; exit 2; }
[[ -x "$agent_bin" && -x "$simulator_bin" && -f "$real_config" && -f "$simulator_manifest" ]] || { echo 'required executable/config is unavailable' >&2; exit 2; }
mkdir -p "$output_dir"
chmod 700 "$output_dir"
agent_pid=
simulator_pid=
started_pids=()
# cleanup 终止并等待本次启动的进程，记录退出后的进程及 socket 残留。
cleanup() {
  for owned_pid in "$agent_pid" "$simulator_pid"; do
    if [[ -n "$owned_pid" ]] && kill -0 "$owned_pid" 2>/dev/null; then kill -TERM "$owned_pid" 2>/dev/null || true; fi
  done
  wait 2>/dev/null || true
  local remaining_processes=0 remaining_sockets=0 owned_pid socket_count
  for owned_pid in "${started_pids[@]}"; do
    if kill -0 "$owned_pid" 2>/dev/null; then
      remaining_processes=$((remaining_processes+1))
      socket_count=$(find "/proc/$owned_pid/fd" -mindepth 1 -maxdepth 1 -lname 'socket:*' 2>/dev/null | wc -l)
      remaining_sockets=$((remaining_sockets+socket_count))
    fi
  done
  printf '{"ownedProcesses":%s,"ownedActiveSockets":%s}\n' "$remaining_processes" "$remaining_sockets" > "$output_dir/cleanup.json"
}
# 正常退出和信号退出共用清理路径，避免失败后留下后台探针。
trap cleanup EXIT
trap 'exit 130' INT TERM
printf '{"profile":"%s","durationSeconds":%s,"simulators":10,"realLinuxAgents":1,"productionHeartbeatSeconds":10}\n' "$profile" "$duration_seconds" > "$output_dir/run.json"
"$agent_bin" -config "$real_config" > "$output_dir/real.stdout.jsonl" 2> "$output_dir/real.events.jsonl" &
agent_pid=$!
started_pids+=("$agent_pid")
"$simulator_bin" -configs "$simulator_manifest" -profile "$profile" -duration "${duration_seconds}s" > "$output_dir/simulator.statistics.jsonl" 2> "$output_dir/simulator.events.jsonl" &
simulator_pid=$!
started_pids+=("$simulator_pid")
printf 'utc,process,pid,cpuSeconds,rssBytes,fileDescriptors,sockets\n' > "$output_dir/resources.csv"
# sample 从指定自有进程的 /proc 读取 CPU、内存、描述符和 socket 数量。
sample() {
  local label=$1 owned_pid=$2 cpu_seconds rss_bytes descriptor_count socket_count
  [[ -d "/proc/$owned_pid" ]] || return 0
  cpu_seconds=$(awk -v hz="$(getconf CLK_TCK)" '{print ($14+$15)/hz}' "/proc/$owned_pid/stat")
  rss_bytes=$(awk '/^VmRSS:/ {print $2*1024}' "/proc/$owned_pid/status")
  descriptor_count=$(find "/proc/$owned_pid/fd" -mindepth 1 -maxdepth 1 2>/dev/null | wc -l)
  socket_count=$(find "/proc/$owned_pid/fd" -mindepth 1 -maxdepth 1 -lname 'socket:*' 2>/dev/null | wc -l)
  printf '%s,%s,%s,%s,%s,%s,%s\n' "$(date -u +%FT%TZ)" "$label" "$owned_pid" "$cpu_seconds" "${rss_bytes:-0}" "$descriptor_count" "$socket_count" >> "$output_dir/resources.csv"
}
# 真实探针提前退出代表观测窗口失效；模拟器结束前持续检查并采样。
while kill -0 "$simulator_pid" 2>/dev/null; do
  if ! kill -0 "$agent_pid" 2>/dev/null; then echo 'real Linux agent exited before the run completed' >&2; exit 1; fi
  sample real "$agent_pid"
  sample simulators "$simulator_pid"
  sleep 5
done
wait "$simulator_pid"
simulator_pid=
kill -TERM "$agent_pid"
wait "$agent_pid"
agent_pid=
