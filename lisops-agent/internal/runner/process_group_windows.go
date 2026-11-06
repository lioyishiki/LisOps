package runner

import "context"

// runCommand 明确拒绝 Windows 执行，不把采集兼容误报为命令执行能力。
func runCommand(_ context.Context, _ Command, _ func(Started) error) Outcome {
	return failure("EXECUTION_PLATFORM_UNSUPPORTED")
}
