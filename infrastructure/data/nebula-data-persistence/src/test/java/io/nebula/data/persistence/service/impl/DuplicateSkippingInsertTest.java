package io.nebula.data.persistence.service.impl;

import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DuplicateSkippingInsertTest {
    @Test
    void isolatesRowsWithSavepointsWhenStatementRollbackIsUnknown() throws SQLException {
        var actual = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID());
        try (Connection connection = actual.getConnection()) {
            var ds = new DelegatingDataSource(actual) {
                @Override
                public Connection getConnection() throws SQLException {
                    var jdbc = spy(super.getConnection());
                    var metadata = spy(jdbc.getMetaData());
                    doReturn("other").when(metadata).getDatabaseProductName();
                    doReturn(metadata).when(jdbc).getMetaData();
                    return jdbc;
                }
            };
            var configuration = configuration(ds);
            var db = new org.springframework.jdbc.core.JdbcTemplate(ds);
            db.execute("create table sample (id int primary key)");
            new TransactionTemplate(new DataSourceTransactionManager(ds)).executeWithoutResult(status ->
                    DuplicateSkippingInsert.execute(configuration, List.of(1, 2, 3), id -> {
                        int count = db.update("insert into sample values (?)", id);
                        // 模拟当前语句先写了一部分，再由唯一约束拒绝，必须撤回这部分。
                        if (id == 2) db.update("insert into sample values (1)");
                        return count;
                    }));
            assertThat(db.queryForList("select id from sample order by id", Integer.class)).containsExactly(1, 3);
        }
    }

    @Test
    void rejectsMissingTransactionsUnconfirmedResultsAndAmbiguousFailures() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID());
        var config = configuration(ds);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        assertThatIllegalStateException().isThrownBy(() -> DuplicateSkippingInsert.execute(config, List.of(1), i -> 1));
        assertThatIllegalStateException().isThrownBy(() -> tx.executeWithoutResult(status ->
                DuplicateSkippingInsert.execute(config, List.of(1), i -> 0)));
        var mixed = new SQLException("duplicate", "23505");
        mixed.setNextException(new SQLException("disconnected", "08006"));
        for (var cause : List.of(new SQLException("foreign key", "23000", 1452), mixed)) {
            var error = new DuplicateKeyException("other", cause);
            assertThatThrownBy(() -> tx.executeWithoutResult(status ->
                    DuplicateSkippingInsert.execute(config, List.of(1), i -> { throw error; }))).isSameAs(error);
        }
    }

    private Configuration configuration(javax.sql.DataSource ds) {
        return new Configuration(new Environment("test", new JdbcTransactionFactory(), ds));
    }
}
