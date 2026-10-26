package io.lisops.controlplane.hosts;

import io.lisops.foundation.http.ApiException;
import java.util.Arrays;
import java.util.Map;
import org.springframework.http.HttpStatus;

final class HostValidation {
    private static final Map<String, String> SORT_COLUMNS = Map.of(
            "name", "h.name", "identifier", "h.identifier", "address", "h.address", "createdAt", "h.created_at");

    private HostValidation() {}

    static String sort(HostTypes.HostFilter filter) {
        String column = SORT_COLUMNS.get(filter.sort());
        if (column == null || filter.page() < 1 || filter.page() > Integer.MAX_VALUE
                || filter.size() < 1 || filter.size() > 100
                || !("asc".equals(filter.order()) || "desc".equals(filter.order()))
                || (filter.name() != null && filter.name().length() > 128)) {
            throw invalid();
        }
        return column + " " + filter.order() + ", h.id " + filter.order();
    }

    static void address(String address) {
        // Numeric dotted forms must stay IPv4; treating malformed octets as DNS would accept invalid addresses.
        boolean valid = address.contains(":") ? ipv6(address)
                : address.matches("[0-9.]+") ? ipv4(address) : dns(address);
        if (!valid) throw invalid();
    }

    private static boolean ipv4(String address) {
        String[] octets = address.split("\\.", -1);
        if (octets.length != 4) return false;
        for (String octet : octets) {
            if (!octet.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(octet) > 255) return false;
        }
        return true;
    }

    private static boolean ipv6(String address) {
        if (!address.matches("[A-Fa-f0-9:.]+") || address.contains(":::")) return false;
        if ((address.startsWith(":") && !address.startsWith("::"))
                || (address.endsWith(":") && !address.endsWith("::"))) return false;
        String[] compression = address.split("::", -1);
        if (compression.length > 2) return false;
        int hextets = ipv6HextetCount(address);
        return hextets >= 0 && (compression.length == 2 ? hextets < 8 : hextets == 8);
    }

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

    private static boolean dns(String address) {
        if (address.isEmpty() || address.length() > 253) return false;
        String hostname = address.endsWith(".") ? address.substring(0, address.length() - 1) : address;
        return Arrays.stream(hostname.split("\\.", -1))
                .allMatch(label -> label.matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"));
    }

    static ApiException invalid() {
        return new ApiException("INVALID_ARGUMENT", "主机参数不符合约束", HttpStatus.BAD_REQUEST);
    }

    static ApiException missing() {
        return new ApiException("NOT_FOUND", "资源不存在", HttpStatus.NOT_FOUND);
    }

    static ApiException conflict() {
        return new ApiException("CONFLICT", "记录重复或数据版本冲突", HttpStatus.CONFLICT);
    }
}
