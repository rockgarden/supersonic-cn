package com.tencent.supersonic.headless.core.utils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReadOnlySqlValidatorTest {

    @Test
    void shouldAcceptSimpleSelect() {
        assertDoesNotThrow(() -> ReadOnlySqlValidator.validate("select * from user", "mysql"));
    }

    @Test
    void shouldAcceptComplexSelect() {
        String sql = "with t as (select a.id, a.name from account a) "
                + "select t.name, count(*) as cnt from t "
                + "where t.id > 100 group by t.name order by cnt desc limit 10";
        assertDoesNotThrow(() -> ReadOnlySqlValidator.validate(sql, "mysql"));
    }

    @Test
    void shouldAcceptMultipleSelectStatements() {
        assertDoesNotThrow(() -> ReadOnlySqlValidator.validate("select 1; select 2; select 3", "mysql"));
    }

    @Test
    void shouldRejectDelete() {
        assertThrows(ReadOnlySqlViolationException.class,
                () -> ReadOnlySqlValidator.validate("delete from user where id=1", "mysql"));
    }

    @Test
    void shouldRejectUpdate() {
        assertThrows(ReadOnlySqlViolationException.class,
                () -> ReadOnlySqlValidator.validate("update user set name='x' where id=1", "mysql"));
    }

    @Test
    void shouldRejectInsert() {
        assertThrows(ReadOnlySqlViolationException.class,
                () -> ReadOnlySqlValidator.validate("insert into user(id,name) values(1,'x')", "mysql"));
    }

    @Test
    void shouldRejectDdl() {
        assertThrows(ReadOnlySqlViolationException.class,
                () -> ReadOnlySqlValidator.validate("drop table user", "mysql"));
        assertThrows(ReadOnlySqlViolationException.class,
                () -> ReadOnlySqlValidator.validate("create table t(id int)", "mysql"));
        assertThrows(ReadOnlySqlViolationException.class,
                () -> ReadOnlySqlValidator.validate("alter table user add column age int", "mysql"));
        assertThrows(ReadOnlySqlViolationException.class,
                () -> ReadOnlySqlValidator.validate("truncate table user", "mysql"));
    }

    @Test
    void shouldRejectMixedStatementsEvenWithLeadingSelect() {
        assertThrows(ReadOnlySqlViolationException.class,
                () -> ReadOnlySqlValidator.validate("select 1; delete from user", "mysql"));
    }

    @Test
    void shouldRejectEmptySql() {
        assertThrows(ReadOnlySqlViolationException.class,
                () -> ReadOnlySqlValidator.validate("   ", "mysql"));
        assertThrows(ReadOnlySqlViolationException.class,
                () -> ReadOnlySqlValidator.validate(null, "mysql"));
    }

    @Test
    void shouldRejectCommentOnlySql() {
        assertThrows(ReadOnlySqlViolationException.class,
                () -> ReadOnlySqlValidator.validate("-- just a comment", "mysql"));
    }

    @Test
    void shouldSupportPostgresqlDialect() {
        assertDoesNotThrow(() -> ReadOnlySqlValidator.validate("select * from orders", "postgresql"));
        assertThrows(ReadOnlySqlViolationException.class,
                () -> ReadOnlySqlValidator.validate("truncate table orders", "postgresql"));
    }

    @Test
    void shouldFallbackToMysqlForUnknownDialect() {
        assertDoesNotThrow(() -> ReadOnlySqlValidator.validate("select * from user", "unknown_db"));
    }
}
