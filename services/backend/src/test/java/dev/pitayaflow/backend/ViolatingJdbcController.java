package dev.pitayaflow.backend;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.RestController;

/** Deliberate violation: a controller reaching straight into JDBC. */
@RestController
class ViolatingJdbcController {
    private final JdbcTemplate db;
    ViolatingJdbcController(JdbcTemplate db) { this.db = db; }
    int count() { return db.queryForObject("SELECT 1", Integer.class); }
}
