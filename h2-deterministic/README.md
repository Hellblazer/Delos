# H2 Deterministic

Deterministic H2 SQL database implementation for replicated state machines.

## Overview

`h2-deterministic` is H2 2.5.252 with changes, so that all members of a group that execute the same SQL store the same. The
types are renamed to `deterministic.org.h2`, next to which an application can have H2 itself.

* **Random numbers** come from a generator that is seeded with the hash of the block. A reader has its own
* **Time** is the height of the block in seconds and the count of transactions in it in microseconds. It never goes back
* **Time zone and language** are UTC and the same for all, whatever the machine has
* **Plans** are searched for with a count of steps, not by the clock
* **Senders** may not use what reaches one member only

What is not sure is in [RISKS.md](RISKS.md).

## Important Notes

⚠️ **Do not import into IDEs**: This module uses package shading and should only be built via Maven. IDEs will show false errors. It must be installed in your local Maven repository via:

```bash
./mvnw clean install -Ppre -DskipTests
```

This module is a required dependency for the `sql-state` module and other replicated state machine implementations.

## Technical Details

`com.hellblazer.delos.h2.SenderSql` holds what the SQL of a transaction may not do. The commands `SHUTDOWN`,
`DROP ALL OBJECTS`, `ALTER USER`, `DROP USER`, `SET`, `CREATE ALIAS`, `CREATE TRIGGER`, `CREATE AGGREGATE`,
`CREATE LINKED TABLE`, `CREATE TABLE`, `BACKUP`, `SCRIPT` and `RUNSCRIPT`, the functions `ABORT_SESSION`,
`CANCEL_SESSION`, `LINK_SCHEMA`, `FILE_READ`, `FILE_WRITE`, `CSVREAD` and `CSVWRITE`, `Database` for changes to a
schema, and `JdbcUtils` for reading Java objects, are copies of H2 2.5.252 that ask it.
`JdbcConnection` is a copy because the driver itself asks for the name of the database, whether it is read only, and the
query timeout. It takes them from the session, without SQL that a transaction may not use.
`ValueStringBase`, `ValueBytesBase`, `ValueNumeric` and `ValueDecfloat` have a hash that is not of the Java process: `ANALYZE`
counts the distinct values of a column by it, and its result is in the checkpoint.
`Optimizer` and `RegularQueryExpressionIndex` are copies because H2 looks for a plan for a limited time. Here it tries a limited
count of plans, and a statement keeps the cost it has found for a view, so all members read the rows in the same order.
`Database` keeps up to 40,000 rows of a result in memory, whatever memory the member has. Rows that are equal in the order
asked for come in another order once a result goes to disk. A database in memory never does that, so all members of a
group have theirs in memory, or all have it in a file. `MAX_MEMORY_ROWS` and `h2.maxMemoryRows` change the limit: use the
same for all members.
`Parser`, `TableView` and `CTE` are copies that count, with `com.hellblazer.delos.h2.Nesting`, how deep a statement and the
views and `WITH` queries it reads are nested, how often their queries are planned, and how much work that is. `Optimizer` ends its search after a
fixed amount of work and takes the best plan it has found.
`com.hellblazer.delos.h2.Work` counts what a transaction does and collects. The copies that count are `TableFilter`,
`IndexCursor`, `MetaIndex`, `MVTable`, `ValueDataType`, `Analyze`, `CommandContainer` and `Tokenizer`, `LocalResult` and
`SelectGroups`, the aggregates and window functions, the functions that make or search text, and the values that hold
text, bytes, arrays and numbers. `Command` and `JdbcStatement` keep the first failures of a batch only, see `BatchFailures`. `StoredWork` counts the length of a check, default or generated value each time that it is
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

## Moving to Another Version of H2

The changes are kept as copies of whole classes in `src/main/java/org/h2`, with the package and name that they have in H2. What
Delos changed in them is not marked everywhere, so `upstream.sh` compares them with the sources of H2:

```bash
./upstream.sh diff DropTable     # what Delos changed in a class, or in all without a name
./upstream.sh stat               # how much, for each class
./upstream.sh merge 2.6.260      # puts the changes on the classes of that version
./upstream.sh review 2.6.260     # new lines of that version that can differ between members
```

1. Read `review`, and the changelog of H2. It finds words like `nanoTime` and `HashSet` only, so it is a start
2. Run `merge`, set `h2.version` in the pom of the repository, and resolve the conflicts. They show the old version too
3. A class that H2 changed and that has no copy is not merged. If the new code needs a change, copy it. Look for methods that
   do in a new place what a copy counts or refuses in the old one, such as `MVTable.updateRows`, and for new functions, also
   those of the compatibility modes, that tell the size of a file or the number of an object
4. Run the tests of this module, `liquibase-modified`, `schemas`, `sql-state` and `delphinius`, and see that jOOQ knows the version
5. Name the version here and in `RISKS.md`. All members have to change at once

To keep this easy:

* Take a class from the version of H2 in the pom, not from another one, and change as few lines as possible
* Put longer code into a class of its own, in `com.hellblazer.delos.h2`, or in `org.h2` if it needs what is private to a package
* Say why in a comment that starts with `Delos:`, and don't format or tidy the rest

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
