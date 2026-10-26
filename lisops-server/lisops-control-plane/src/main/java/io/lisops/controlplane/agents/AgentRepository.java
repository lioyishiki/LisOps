package io.lisops.controlplane.agents;

import io.lisops.foundation.http.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AgentRepository {
    private static final Map<String,String> SORTS = Map.of("createdAt", "created_at", "name", "name", "lastValidHeartbeatAt", "last_valid_heartbeat_at");
    private final JdbcTemplate jdbc;

    public AgentRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Secret(AgentTypes.Agent agent, String digest, String generation, long credentialVersion,
                         String gatewayId, String connectionId, long connectionCredentialVersion) {
        @Override public String toString() { return "AgentSecret[credentials=REDACTED]"; }
    }
    public record NewAgent(UUID id, UUID bindingId, AgentTypes.Registration registration, String digest, String generation,
                           List<String> capabilities) {
        @Override public String toString() { return "NewAgent[id="+id+",credentials=REDACTED]"; }
    }
    public record Filter(int page, int size, AgentTypes.Status status, String sort, String direction) {
        public Filter {
            if (page < 1 || size < 1 || size > 100 || !SORTS.containsKey(sort) || !Set.of("asc","desc").contains(direction)) {
                throw new ApiException("VALIDATION_ERROR", "探针分页或排序参数无效", HttpStatus.BAD_REQUEST);
            }
        }
    }

    public void insert(NewAgent agent) {
        var registration = agent.registration();
        int inserted=jdbc.update("""
                INSERT INTO agents(id,host_id,binding_id,name,platform,capabilities,declared_capabilities,secret_digest,recovery_generation)
                SELECT ?,?,?,?, ?,string_to_array(?,','),string_to_array(?,','),?,?
                WHERE EXISTS (SELECT 1 FROM hosts WHERE id=? AND platform=? AND deleted_at IS NULL)
                """, agent.id(),registration.hostId(),agent.bindingId(),registration.name().strip(),registration.platform().name(),
                String.join(",",agent.capabilities()),String.join(",",registration.capabilities()),agent.digest(),agent.generation(),
                registration.hostId(),registration.platform().name());
        if (inserted!=1) throw new ApiException("AGENT_PLATFORM_MISMATCH","探针平台与主机资产不一致",HttpStatus.BAD_REQUEST);
        jdbc.update("UPDATE hosts SET registration_status='REGISTERED',updated_at=clock_timestamp() WHERE id=?",registration.hostId());
    }

    public Secret secret(UUID id) {
        List<Secret> agents = jdbc.query("SELECT a.* FROM agents a JOIN hosts h ON h.id=a.host_id WHERE a.id=? AND h.deleted_at IS NULL FOR UPDATE OF a",
                this::secretRow,id);
        if (agents.isEmpty()) throw missing();
        return agents.getFirst();
    }

    public AgentTypes.Agent find(UUID id) {
        List<AgentTypes.Agent> agents = jdbc.query("SELECT a.* FROM agents a JOIN hosts h ON h.id=a.host_id WHERE a.id=? AND h.deleted_at IS NULL",this::agentRow,id);
        if (agents.isEmpty()) throw missing();
        return agents.getFirst();
    }

    public AgentTypes.Page page(Filter filter, Set<UUID> hosts) {
        if (hosts.isEmpty()) return new AgentTypes.Page(List.of(),0,filter.page(),filter.size());
        List<Object> parameters = new ArrayList<>(hosts);
        String predicate = " FROM agents a JOIN hosts h ON h.id=a.host_id WHERE h.deleted_at IS NULL AND a.host_id IN ("
                + String.join(",",java.util.Collections.nCopies(hosts.size(),"?")) + ")";
        if (filter.status()!=null) { predicate += " AND a.status=?"; parameters.add(filter.status().name()); }
        Long total = jdbc.queryForObject("SELECT count(*)"+predicate,Long.class,parameters.toArray());
        parameters.add(filter.size()); parameters.add(((long)filter.page()-1)*filter.size());
        List<AgentTypes.Agent> agents = jdbc.query("SELECT a.*"+predicate+" ORDER BY a."+SORTS.get(filter.sort())+" "+filter.direction()
                +" NULLS LAST,a.id LIMIT ? OFFSET ?",this::agentRow,parameters.toArray());
        return new AgentTypes.Page(agents,total,filter.page(),filter.size());
    }

    public void rename(UUID id, String name) { jdbc.update("UPDATE agents SET name=?,updated_at=clock_timestamp() WHERE id=?",name.strip(),id); }
    public void rotate(UUID id, String digest) {
        jdbc.update("""
                UPDATE agents SET secret_digest=?,credential_version=credential_version+1,status='OFFLINE',
                    disconnect_reason='CREDENTIAL_ROTATED',updated_at=clock_timestamp() WHERE id=? AND revoked_at IS NULL
                """,digest,id);
    }
    public void revoke(UUID id, Instant now) {
        jdbc.update("UPDATE agents SET status='REVOKED',revoked_at=?,disconnect_reason='CREDENTIAL_REVOKED',updated_at=? WHERE id=? AND revoked_at IS NULL",
                Timestamp.from(now),Timestamp.from(now),id);
    }
    public List<Secret> online() { return jdbc.query("SELECT * FROM agents WHERE status='ONLINE'",this::secretRow); }

    private Secret secretRow(ResultSet row, int index) throws SQLException {
        return new Secret(agentRow(row,index),row.getString("secret_digest"),row.getString("recovery_generation"),
                row.getLong("credential_version"),row.getString("gateway_id"),row.getString("connection_id"),row.getLong("connection_credential_version"));
    }
    private AgentTypes.Agent agentRow(ResultSet row, int index) throws SQLException {
        String[] capabilities = (String[])row.getArray("capabilities").getArray();
        return new AgentTypes.Agent(row.getObject("id",UUID.class),row.getObject("host_id",UUID.class),row.getString("name"),
                AgentTypes.Platform.valueOf(row.getString("platform")),List.copyOf(Arrays.asList(capabilities)),
                AgentTypes.Status.valueOf(row.getString("status")),instant(row.getTimestamp("last_valid_heartbeat_at")),
                row.getLong("connection_epoch"),row.getString("disconnect_reason"),instant(row.getTimestamp("created_at")),instant(row.getTimestamp("revoked_at")));
    }
    private static Instant instant(Timestamp stamp) { return stamp==null ? null : stamp.toInstant(); }
    static ApiException missing() { return new ApiException("NOT_FOUND","探针不存在",HttpStatus.NOT_FOUND); }
}
