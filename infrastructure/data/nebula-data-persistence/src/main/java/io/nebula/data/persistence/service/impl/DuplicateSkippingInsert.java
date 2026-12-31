package io.nebula.data.persistence.service.impl;

import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.ExecutorType;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.Collection;
import java.util.function.ToIntFunction;

/** 只忽略数据库已确认的唯一键冲突，所有行共用 Mapper 所在的写事务。 */
final class DuplicateSkippingInsert {

    private DuplicateSkippingInsert() {}

    static <T> void execute(Configuration configuration, Collection<T> rows, ToIntFunction<T> insert) {
        if (configuration.getDefaultExecutorType() == ExecutorType.BATCH) {
            throw new IllegalStateException("saveBatchIgnore 要求每次插入立即返回影响行数");
        }
        DataSource dataSource = configuration.getEnvironment().getDataSource();
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !(TransactionSynchronizationManager.getResource(dataSource) instanceof ConnectionHolder holder)) {
            throw new IllegalStateException("saveBatchIgnore 需要当前数据源的写事务");
        }
        try {
            Connection connection = holder.getConnection();
            if (connection.getAutoCommit() || holder.isRollbackOnly()) {
                throw new IllegalStateException("saveBatchIgnore 需要可提交的事务");
            }
            String database = connection.getMetaData().getDatabaseProductName();
            // H2 和 MySQL InnoDB 在重复键错误时只回滚当前语句。其他数据库显式隔离每一行。
            boolean savepointRequired = !"MySQL".equals(database) && !"H2".equals(database);
            for (T row : rows) {
                Savepoint point = savepointRequired ? connection.setSavepoint() : null;
                try {
                    if (insert.applyAsInt(row) != 1) {
                        throw new IllegalStateException("saveBatchIgnore 未能确认单行插入结果");
                    }
                } catch (DuplicateKeyException duplicate) {
                    if (!isUniqueViolation(duplicate) || holder.isRollbackOnly()) {
                        throw duplicate;
                    }
                    if (point != null) {
                        connection.rollback(point);
                    }
                }
                if (point != null) {
                    connection.releaseSavepoint(point);
                }
            }
        } catch (SQLException ex) {
            throw new DataAccessResourceFailureException("无法隔离批量插入的事务", ex);
        }
    }

    private static boolean isUniqueViolation(DuplicateKeyException error) {
        if (!(error.getMostSpecificCause() instanceof SQLException sql) || sql.getNextException() != null) {
            return false;
        }
        return "23505".equals(sql.getSQLState()) || ("23000".equals(sql.getSQLState())
                && switch (sql.getErrorCode()) {
                    case 1, 1062, 2601, 2627 -> true;
                    default -> false;
                });
    }
}
