# H2 Deterministic

Deterministic H2 SQL database implementation for replicated state machines.

## Overview

`h2-deterministic` provides a modified H2 database that executes SQL deterministically across all replicas. This is essential for Byzantine fault-tolerant state machines where all nodes must produce identical results from the same sequence of operations.

## Key Features

* **Deterministic execution**: Guaranteed identical results on all replicas for the same SQL sequence
* **Package shading**: Self-contained dependencies to avoid conflicts with application H2 versions
* **Byzantine-safe**: No randomization, consistent ordering, reproducible behavior
* **Full H2 compatibility**: Standard SQL, views, DDL/DML, stored procedures

## Important Notes

⚠️ **Do not import into IDEs**: This module uses package shading and should only be built via Maven. IDEs will show false errors. It must be installed in your local Maven repository via:

```bash
./mvnw clean install -Ppre -DskipTests
```

This module is a required dependency for the `sql-state` module and other replicated state machine implementations.

## Technical Details

See [RISKS.md](RISKS.md) for determinism guarantees, known limitations, and Byzantine safety considerations.

`com.hellblazer.delos.h2.SenderSql` holds what the SQL of a transaction may not do. The commands `SHUTDOWN`,
`DROP ALL OBJECTS`, `ALTER USER`, `DROP USER`, `SET`, `CREATE ALIAS`, `CREATE TRIGGER`, `CREATE AGGREGATE`,
`CREATE LINKED TABLE`, `CREATE TABLE`, `BACKUP`, `SCRIPT` and `RUNSCRIPT`, the functions `ABORT_SESSION`,
`CANCEL_SESSION`, `LINK_SCHEMA`, `FILE_READ`, `FILE_WRITE`, `CSVREAD` and `CSVWRITE`, `Database` for changes to a
schema, and `JdbcUtils` for reading Java objects, are copies of H2 2.2.224 that ask it.
`JdbcConnection` is a copy because the driver itself asks for the name of the database, whether it is read only, and the
query timeout. It takes them from the session, without SQL that a transaction may not use.
`Optimizer` and `QueryExpressionIndex` are copies because H2 looks for a plan for a limited time. Here it tries a limited
count of plans, and a statement keeps the cost it has found for a view, so all members read the rows in the same order.
`Database` keeps up to 40,000 rows of a result in memory, whatever memory the member has. Rows that are equal in the order
asked for come in another order once a result goes to disk. A database in memory never does that, so all members of a
group have theirs in memory, or all have it in a file. `MAX_MEMORY_ROWS` and `h2.maxMemoryRows` change the limit: use the
same for all members.
`Parser` and `TableView` are copies that count, with `com.hellblazer.delos.h2.Nesting`, how deep a statement and the views
it reads are nested, how often their queries are planned, and how much work that is. `Optimizer` ends its search after a
fixed amount of work and takes the best plan it has found.
`com.hellblazer.delos.h2.Work` counts what a transaction does and collects. The copies that count are `TableFilter`,
`IndexCursor`, `MetaIndex`, `MVTable`, `ValueDataType`, `Analyze`, `CommandContainer` and `Tokenizer`, `LocalResult` and
`SelectGroups`, the aggregates and window functions, the functions that make or search text, and the values that hold
text, bytes, arrays and numbers. `StoredWork` counts the length of a check, default or generated value each time that it is
evaluated. `AlterTableAlterColumn` counts the copy of a table before it changes anything, and is not refused halfway.
`Table`, `Column` and `CheckedTable` keep what several tables or a renamed table would lose over a restart or a checkpoint:
a sequence that a column only names is of the schema and stays when the table goes, and a check is kept without the name of
its table.
`RightOwner` goes through the roles without calls inside of each other. Nothing may be counted that differs between a member that has executed all transactions and
one that has restored a checkpoint: not what is read from a file or a cache, nor whether a large object is in its row.
See [What a Sender May Do](../sql-state/README.md#what-a-sender-may-do). `DROP SCHEMA ... CASCADE` looks for tables and domains
of other schemas that need something of the schema before it removes anything. A domain that is named in a `CAST`, and what the
default or the check of a domain names, can't be dropped. The synonyms of a schema go with it. The columns of a table with
synonyms can be changed, by the name of the table and not by a synonym, and no table or view takes the name of a synonym.
A view knows each table that its text names, also in the queries inside of it, and is compiled again when one of them changes.

## Related Modules

* **liquibase-modified** - Modified Liquibase with deterministic behavior paired with H2
* **sql-state** - Replicated SQL state machines using this H2 implementation
* **schemas** - Database schema definitions

## Build Commands

Build this module with dependencies:
```bash
./mvnw install -pl h2-deterministic
```

Build with the pre-release profile (required first-time):
```bash
./mvnw clean install -Ppre -DskipTests
```

## Testing

This module includes tests for determinism verification:
```bash
./mvnw test -pl h2-deterministic
```

---

Copyright (c) 2026, Hal Hildebrand.
All rights reserved.
GNU Affero General Public License
For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
