package com.tencent.supersonic.headless.core.utils;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;

import java.util.List;

/**
 * Read-only SQL validator for the user-facing SQL editor.
 *
 * <p>Ensures the SQL body only contains SELECT statements, rejecting any DML/DDL write
 * operation (INSERT/UPDATE/DELETE/REPLACE/CREATE/ALTER/DROP/TRUNCATE/GRANT/CALL/EXECUTE etc.)
 * before it reaches JDBC execution.
 */
public class ReadOnlySqlValidator {

    private static final int MAX_STATEMENTS = 50;

    private static final String ERROR_MSG =
            "仅支持SELECT查询语句，禁止执行写操作，请检查SQL是否正确";

    private ReadOnlySqlValidator() {
    }

    /**
     * Validate the given SQL only contains SELECT statements.
     *
     * @param sql    the SQL body to validate
     * @param dbType target database type (e.g. mysql, postgresql, h2), used for parsing dialect
     * @throws ReadOnlySqlViolationException when the SQL contains non-SELECT statements
     */
    public static void validate(String sql, String dbType) {
        if (sql == null || sql.trim().isEmpty()) {
            throw new ReadOnlySqlViolationException(ERROR_MSG);
        }
        List<SQLStatement> statements = SQLUtils.parseStatements(sql, resolveDbType(dbType));
        if (statements == null || statements.isEmpty()) {
            throw new ReadOnlySqlViolationException(ERROR_MSG);
        }
        if (statements.size() > MAX_STATEMENTS) {
            throw new ReadOnlySqlViolationException(
                    String.format("SQL语句数量超过上限(%d)，仅支持SELECT查询", MAX_STATEMENTS));
        }
        for (SQLStatement statement : statements) {
            if (!(statement instanceof SQLSelectStatement)) {
                throw new ReadOnlySqlViolationException(ERROR_MSG);
            }
        }
    }

    private static DbType resolveDbType(String dbType) {
        if (dbType == null || dbType.trim().isEmpty()) {
            return DbType.mysql;
        }
        try {
            return DbType.valueOf(dbType.trim().toLowerCase());
        } catch (IllegalArgumentException e) {
            return DbType.mysql;
        }
    }
}
