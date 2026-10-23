package io.lisops.foundation.persistence;

import org.springframework.jdbc.core.JdbcTemplate;

public final class SchemaVersionRepository {
    private final JdbcTemplate jdbcTemplate;

    public SchemaVersionRepository(JdbcTemplate jdbcTemplate) { this.jdbcTemplate = jdbcTemplate; }

    public String currentVersion() {
        return jdbcTemplate.queryForObject("SELECT schema_version FROM foundation_schema_metadata WHERE singleton_id = 1", String.class);
    }
}
