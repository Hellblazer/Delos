/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.state;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Reading the parentheses of DDL as syntax must not admit a single call that was refused
 *
 * @author hal.hildebrand
 */
public class FunctionWhitelistDdlTest {

    @ParameterizedTest
    @ValueSource(strings = { "create table t(i int)", "CREATE TABLE IF NOT EXISTS s.t (i INT, v VARCHAR (20))",
                             "create cached table t(a timestamp(3) with time zone, b double precision, c binary varying(8))",
                             "create local temporary table t(i int)", "create table \"S\".t(i int, name varchar(3))",
                             "create table t(i int, primary key (i), unique (i))",
                             "create table t(i int references u(id), j int default (1 + 2))",
                             "create table t(s varchar(9) default 'a; -- b' check (s <> ')'), n numeric(4))",
                             "create index on s.t(a, b)", "create spatial index if not exists i on t(a)",
                             "create or replace view v(a, b) as select 1, 2", "create table t(i int) ;",
                             "alter table if exists s.t add v varchar(2)", "alter table t add (a int, b char(2))",
                             "alter table t add foreign key (a) references s.u(b)" })
    public void theParenthesesOfDdlAreNotCalls(String sql) {
        assertDoesNotThrow(() -> FunctionWhitelist.validate(sql, true));
    }

    @ParameterizedTest
    @ValueSource(strings = { // calls in expression position
                             "create table t(i int default evil(1))", "create table t(i int default (evil(1)))",
                             "create table t(i int check (evil(i) > 0))", "create table t(i int, check (evil(i) > 0))",
                             "create table t(i int, j int as evil(i))", "create table t(i int, j int as (evil(i)))",
                             "create table t(i int generated always as (evil(1)))",
                             "create table t(i int default rand())", "create table t(i int default now())",
                             "create view v(a) as select evil(1)", "create table t(i int) as select evil(1)",
                             "create table t as select x from u where evil(x) > 0",
                             "create index i on t(evil(a))",
                             "alter table t add v int default evil(1)", "alter table t add check (evil(v))",
                             "alter table t alter column v set default evil(1)",
                             // a type's name in expression position is a call like any other
                             "create table t(i int default decimal(1))", "create table t(i int check (varchar(i) > 0))",
                             "create table t(i int default x decimal(1))", "create table t(i int, decimal(1))",
                             "create view v as select decimal(1)", "create table t(a) as select a, b decimal(1) from u",
                             "alter table t alter column v set default varchar(1)",
                             "create table t(s varchar(9) default 'evil(1)')",
                             // not a type, so not a type's parentheses
                             "create table t(i evil(1))", "create table t(i int evil(1))", "create table t(evil(1))",
                             "create table t(i int, evil(1))",
                             // forbidden names stay forbidden wherever they stand
                             "create table rand(i int)", "create table t(i int references random_uuid(id))",
                             // not one plain DDL statement, so read as before
                             "create table t(i int); call evil(1)", "create table t(i int) -- ; evil(1)",
                             "create table t(i int /* */)", "create table t(i int) // x",
                             "create table t(i int default $$x$$)", "select evil(1)", "call evil(1)",
                             "insert into s.t(a) values (1)", "create alias a for 'x.y' call evil(1)",
                             "explain create table t(i int)" })
    public void aCallIsStillRefused(String sql) {
        assertThrows(SQLException.class, () -> FunctionWhitelist.validate(sql));
        assertThrows(SQLException.class, () -> FunctionWhitelist.validate(sql, true));
    }

    @ParameterizedTest
    @ValueSource(strings = { "create table t(i int)", "create index on s.t(a)", "alter table t add v varchar(2)" })
    public void withoutTheGateDdlIsReadAsBefore(String sql) {
        assertThrows(SQLException.class, () -> FunctionWhitelist.validate(sql));
        assertThrows(SQLException.class, () -> FunctionWhitelist.validate(sql, false));
    }
}
