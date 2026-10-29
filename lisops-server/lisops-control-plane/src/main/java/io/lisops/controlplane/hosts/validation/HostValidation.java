package io.lisops.controlplane.hosts.validation;

import io.lisops.controlplane.hosts.dto.HostTypes;
import io.lisops.foundation.http.ApiException;
import java.util.Arrays;
import java.util.Map;
import org.springframework.http.HttpStatus;

/** 校验主机地址与分页排序边界，不进行 DNS 或网络解析。 */
public final class HostValidation {
    private static final Map<String, String> SORT_COLUMNS = Map.of(
            "name", "h.name", "identifier", "h.identifier", "address", "h.address", "createdAt", "h.created_at");

    /** 禁止实例化只提供静态规则与类型定义的工具容器。 */
    private HostValidation() {}

    /**
     * 校验分页和排序白名单，并以主机 EntityId 作为稳定的同值排序条件。
     *
     * @param filter 包含分页、排序与分组、名称、注册状态的组合条件
     * @return 通过白名单校验且附有同方向 EntityId 次排序的 SQL 排序片段
     * @throws ApiException 排序字段或方向没有命中允许的白名单
     */
    public static String sort(HostTypes.HostFilter filter) {
        String column = SORT_COLUMNS.get(filter.sort());
        if (column == null || filter.page() < 1 || filter.page() > Integer.MAX_VALUE
                || filter.size() < 1 || filter.size() > 100
                || !("asc".equals(filter.order()) || "desc".equals(filter.order()))
                || (filter.name() != null && filter.name().length() > 128)) {
            throw invalid();
        }
        return column + " " + filter.order() + ", h.id " + filter.order();
    }

    /**
     * 按字面格式区分 IPv4、IPv6 和主机名，不发起任何网络解析。
     *
     * @param address 待验证或持久化的主机字面地址，不进行网络解析
     * @throws ApiException 地址不是合法的 IPv4、IPv6 或 DNS 字面格式
     */
    public static void address(String address) {
        // 纯数字点分形式必须按 IPv4 校验，不能把非法地址段降级为主机名放行。
        boolean valid = address.contains(":") ? ipv6(address)
                : address.matches("[0-9.]+") ? ipv4(address) : dns(address);
        if (!valid) throw invalid();
    }

    /**
     * 要求四段规范十进制地址，拒绝空段、前导零和超出 255 的值。
     *
     * @param address 待验证或持久化的主机字面地址，不进行网络解析
     * @return 输入恰有四段规范十进制且每段不大于 255 时为 true
     */
    private static boolean ipv4(String address) {
        String[] octets = address.split("\\.", -1);
        if (octets.length != 4) return false;
        for (String octet : octets) {
            if (!octet.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(octet) > 255) return false;
        }
        return true;
    }

    /**
     * 校验冒号与压缩规则，并核对完整或压缩地址所占的 16 位段数量。
     *
     * @param address 待验证或持久化的主机字面地址，不进行网络解析
     * @return 分隔、压缩规则及总段数都满足 IPv6 字面格式时为 true
     */
    private static boolean ipv6(String address) {
        if (!address.matches("[A-Fa-f0-9:.]+") || address.contains(":::")) return false;
        if ((address.startsWith(":") && !address.startsWith("::"))
                || (address.endsWith(":") && !address.endsWith("::"))) return false;
        String[] compression = address.split("::", -1);
        if (compression.length > 2) return false;
        int hextets = ipv6HextetCount(address);
        return hextets >= 0 && (compression.length == 2 ? hextets < 8 : hextets == 8);
    }

    /**
     * 计算 IPv6 段数，将合法末尾 IPv4 按两段计入，异常格式返回负值。
     *
     * @param address 待验证或持久化的主机字面地址，不进行网络解析
     * @return 占用的 16 位段数，IPv4 尾部计两段；格式非法时为 -1
     */
    private static int ipv6HextetCount(String address) {
        int hextets = 0;
        String[] tokens = address.split(":", -1);
        for (int index = 0; index < tokens.length; index++) {
            String token = tokens[index];
            if (token.isEmpty()) continue;
            if (token.contains(".")) {
                if (index != tokens.length - 1 || !ipv4(token)) return -1;
                hextets += 2;
            } else if (token.matches("[A-Fa-f0-9]{1,4}")) hextets++;
            else return -1;
        }
        return hextets;
    }

    /**
     * 校验总长与逐标签格式，允许合法末尾根点而不查询 DNS。
     *
     * @param address 待验证或持久化的主机字面地址，不进行网络解析
     * @return 总长及每个标签均符合主机名字面格式时为 true，不表示 DNS 可解析
     */
    private static boolean dns(String address) {
        if (address.isEmpty() || address.length() > 253) return false;
        String hostname = address.endsWith(".") ? address.substring(0, address.length() - 1) : address;
        return Arrays.stream(hostname.split("\\.", -1))
                .allMatch(label -> label.matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"));
    }

    /**
     * 构造主机参数不符合约束的统一错误。
     *
     * @return 错误码为 {@code INVALID_ARGUMENT} 的业务异常对象，由调用方决定何时抛出
     */
    public static ApiException invalid() {
        return new ApiException("INVALID_ARGUMENT", "主机参数不符合约束", HttpStatus.BAD_REQUEST);
    }

    /**
     * 构造资产、分组或授权不存在的统一错误。
     *
     * @return 错误码为 {@code NOT_FOUND} 的业务异常对象，由调用方决定何时抛出
     */
    public static ApiException missing() {
        return new ApiException("NOT_FOUND", "资源不存在", HttpStatus.NOT_FOUND);
    }

    /**
     * 构造重复记录或乐观锁版本冲突错误。
     *
     * @return 错误码为 {@code CONFLICT} 的业务异常对象，由调用方决定何时抛出
     */
    public static ApiException conflict() {
        return new ApiException("CONFLICT", "记录重复或数据版本冲突", HttpStatus.CONFLICT);
    }
}
