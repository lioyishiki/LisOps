package io.lisops.contracts.task;

import java.util.List;
import java.util.Map;

/** 维护首版 Linux 只读命令目录，绝对路径与独立 argv 不接受客户端覆盖。 */
public final class CommandCatalog {
    public static final int VERSION = 1;
    private static final Map<String, Command> COMMANDS = Map.of(
            "uname", new Command("uname", VERSION, "linux", "/usr/bin/uname", List.of("-a"), true, true),
            "id", new Command("id", VERSION, "linux", "/usr/bin/id", List.of(), true, true));

    /** 禁止实例化固定目录。 */
    private CommandCatalog() {}

    /** 命令可信快照；安全重试必须由目录显式声明，不能由请求声明。 */
    public record Command(String id, int version, String platform, String executable,
                          List<String> arguments, boolean readOnly, boolean safeRetry) {}

    /**
     * 查询目录，未知命令明确拒绝。
     * @param id 固定目录编码
     * @return 当前命令定义
     */
    public static Command require(String id) {
        Command command = COMMANDS.get(id);
        if (command == null) throw new IllegalArgumentException("未知命令目录编码");
        return command;
    }

    /**
     * 返回稳定顺序的目录，供授权界面展示。
     * @return 首版只读命令列表
     */
    public static List<Command> commands() {
        return COMMANDS.values().stream().sorted(java.util.Comparator.comparing(Command::id)).toList();
    }
}
