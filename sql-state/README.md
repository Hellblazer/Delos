# Delos Replicated SQL State Machine

The  _sql-state_  module provides a high-fidelity SQL Materialized View from a linear log in the form of a SQL database.
This SQL database has a single writer, which is the linear log fed into the SqlStateMachine.
The log is a sequence of transactions to execute against the current SQL state of the database. As these transactions
can contain SQL Data Definition Language statements,
this also means that the manipulation of the meta-data of the SQL database is also part of the log. This allows this
system to provide a full-featured
SQL database that represents the "current state" of the linear log. This is, in essence, a Materialized View. This model
includes stored procedures, triggers, functions, indexes as well as schemas, tables, types, and even views (a
view with a view).

## Model

The input to the SQL state machine is a linear log of SQL commands. This log is composed of Blocks of transactions,
which are submitted, in order, to the state machine for execution.
Each transaction is then executed against the local database that represents the materialized view of this state.
Results may be returned from these transactions,
such as the _Call_ results from a SQL function. Arguments may be supplied as well, which essentially means that each of
the executed transactions by this module
represents a kind of anonymous stored procedure executed at the "server" - in this case, the in embedded H2 Database for
this CHOAM log that represents its materialized view.

### Transaction Execution

Transaction exeution is performed via the single JDBC connection to the underlying H2 database. This implies that the
contents of the transactions are representable
with H2 SQL. Sadly, "generic" SQL is not really a thing, but a convention, and so this is not a  _generic_  SQL
execution. Further, the transaction execution model
is JDBC, which constrains the styles of interaction as well as the argument value and return types.

When a transaction is submitted, the client submitting the transaction can provide a function to execute when the
transaction is finalized. This function takes
the value returned — possibly null - and the error raised - if any. This means that calls, scripts, prepared statements,
etc, and return values in addition to
the normal SQL execution, providing a very powerful mechanism for transactions against an SQL store that we normally
take
for granted.

### Database Compatibility

Note that the H2 database has the ability to  _emulate_  several popular databases (it's one of
its [fine selling points](http://www.h2database.com/html/features.html#compatibility)). Currently, this is only
available on the JDBC connection creation to the H2 embedded instance and thus is not currently supported by Delos.
This will be accomidated in the future.

### Schema Evolution

The SQL state machine supports the full gamut of the SQL Data Definition Language (DDL). Note, however, that for H2 and
thus the SQL state machine, DDL is not transactional, and the current transaction will be committed on each DDL
statement. The DDL statements cannot be rolled back. Thus, one can wedge one's self quite easily with ill-advised schema
evolution strategies. In the interests of providing as many sharp knives as needed, there are currently no restrictions
on DDL.

Schema may also be maintained by executing [Liquibase](https://docs.liquibase.com/home.html) Migration transactions.
This transaction type includes a Liquibase command and change log that is applied to the H2 SQL store. Note that the
actual change log is not stored in the DB, rather it exists only in the CHOAM log.

### Transaction Types

Transactions are one of the following types, and are represented as Protobuffs defined in the sql-state.proto file.

* Statement
* Call
* Batch
* BatchUpdate
* Script
* BatchedTransaction
* Migration

#### Statement

The Statement is the equivalent of the JDBC SQL prepared statement with or without arguments.

#### Call

The Call is the transaction to execute SQL stored procedure Calls.

#### Batch

A Batch of SQL statements with no arguments, executed in order

#### BatchUpdate

A Single prepared statement that is executed in batch with a list of arguments, one argument set per batch entry

#### Script

A Java function that accepts an SQL connection and may return results — basically an anonymous function. Refused after
the genesis unless the group allows it, see [What a Sender May Do](#what-a-sender-may-do)

#### BatchedTransaction

This is a batch of any of the types (even recursively), executed in order in a single transaction

#### Migration

A Liquibase Database migration. Refused after the genesis unless the group allows it, see
[What a Sender May Do](#what-a-sender-may-do)

## Idempotency Keys

A transaction may carry the key of the logical write it is an attempt at (`Txn.idempotencyKey`, 1 to 128 bytes). The
keyed overloads of `Mutator.execute` and `Mutator.BatchBuilder.submit` take an `IdempotencyKey`, and every resubmission
they make carries it.

The state machine records the key in `delos_internal.idempotency`, in the H2 transaction that commits the work, with the
block height and a digest of the transaction. A later transaction with a recorded key is not executed:

- **The same write** (the same digest) completes with `AlreadyAppliedException`, which carries the first application's
  result where that was kept. The keyed `Mutator` methods turn a kept result back into a normal completion, so a repeated
  call returns what the first one did.
- **A different write** completes with `IdempotencyKeyConflictException`, on every member alike. Retrying cannot help,
  and the keyed methods do not retry it.

The digest is of the ordered bytes, so send the transaction you sent before. Building it again is not always enough:
`Mutator.resourcesFrom` stamps the time into the archive of a change log, so a rebuilt migration is a different write.
A sender whose transaction carries a value read afresh on each call declares the digest itself
(`Mutator.execute(call, sameWriteAs, note, timeout, key)`): the digest is then of `sameWriteAs`, and `note`, up to 64
bytes, is kept with the key and handed back with the first result.

Results that are kept: update counts, a call's out parameter values and the height that applied it, a migration's flag,
a script's scalar return value, a `Statement` that answered no rows, and a batched transaction made of these. **Result
sets are not kept.** A repeated call therefore returns its out parameter values with an empty list of result sets, and a
repeated `Statement` that answered rows completes with `AlreadyAppliedException`. So does a result over 64 KiB, and a
script returning anything other than a boolean, number, string or byte array.

The key is recorded only for work that was applied. Work that fails leaves its key unused. Keys do not make a transaction atomic: DDL and migrations
commit as they go, and so do stored procedures that commit (`UniKERL` appends do). If such work fails part way, what
committed stays, the key is not recorded, and a retry runs the work again.

### ShardedOracle and ShardedKERL

In the model module every write runs under one key. The overloads that generate it protect the retries made inside that
one call: the `Mutator`'s resubmission and, for `ShardedOracle`'s `(x, retries)` methods, their further rounds. Calling
the method again is a new write.

The overloads that take an `IdempotencyKey` (`(x, key)` and `(x, retries, key)` on `ShardedOracle`;
`append(event, key)`, `append(attachments, key)` and `append(events, attachments, key)` on `ShardedKERL`) also protect
the caller's own repeats, from another process too, for as long as the key is remembered. A repeat answers as the first
application did: with the height it was applied at, which is also the time that write recorded. The clock given to
`ShardedOracle` must be the height of the last block executed here, as `Domain`'s is.

### Enabling, and the upgrade condition

Keys are ignored until an `IdempotencyConfig` transaction has been applied
(`mutator.execute(Mutator.idempotencyConfig(0), timeout)`). Until then the state machine behaves, and its checkpoints
look, as they did before keys existed. New `Domain` groups include that transaction in their genesis, so the members
that form a new group must run the same version: genesis blocks built with and without it differ.

A `Statement` or `Call` that answers no rows, as DML does, used to fail and be rolled back. It succeeds once keys are
enabled and not before, since members of the earlier version still roll it back.

The function whitelist, which checks a `Statement`, used to read the parentheses of DDL as calls, so that
`create table s.t(i int)` was refused as an unknown function `T()`. Once keys are enabled, and not before, the column
list, constraint and type length parentheses of a single `CREATE TABLE`, `VIEW` or `INDEX` or `ALTER TABLE` statement
are read as DDL. A function in a default, a check or a query is checked as before, and a statement with a comment in it
is read as before.

**Send the configuration transaction only after every member runs a version that knows it.** An older member ignores
both the transaction and the key, so it executes a duplicate that the others skip, and the replicas diverge. After it,
no member may be downgraded and no older member may join. There is no way to turn keys off again.

### How long a key is remembered

`IdempotencyConfig.retentionBlocks` (0 means 10,000) is replicated state. A key recorded at block height h is
recognised up to and including height h + retention, and is deleted when a later block begins. **A retry that arrives
after that is applied again.** Sending the transaction again changes the retention from the next block on. The session
bounds its retries in time, not in blocks, and the protocol does not bound how many blocks are produced in a given
time, so no retention guarantees that every retry is recognised. Every remembered key is a row in the H2 database and
in each checkpoint.

## What a Sender May Do

Every member executes every transaction, so a transaction that ends the state of one member ends it on all of them, and
does so again when they execute the chain after a restart. Two rules follow from that. The database checks them where a
command is executed, so they also hold for SQL inside a procedure, a trigger, a script, a migration or
`EXECUTE IMMEDIATE`.

**Always refused**, in the genesis too:

- a change to the schema `delos_internal` or to anything in it. Reading it is allowed
- `SHUTDOWN` in all its forms, and `DROP ALL OBJECTS`
- `ALTER USER` and `DROP USER`, as the members connect with the one user there is
- `ABORT_SESSION` and `CANCEL_SESSION`, as the members execute everything in one session
- `SET ALLOW_LITERALS`, `SET CLUSTER` and `SET EXCLUSIVE`, after which the members cannot go on
- `SET IGNORECASE`, which would change the type of the `VARCHAR` columns there are on a member that restores a checkpoint.
  Use the type `VARCHAR_IGNORECASE`
- `ALTER TABLE ... SET REFERENTIAL_INTEGRITY`, which the database does not write down, so a member that restores a checkpoint
  would not have it. `SET REFERENTIAL_INTEGRITY` is for all tables, and can be used
- a query in a default, `ON UPDATE`, generated value or check. After a table or view that it reads was renamed or replaced,
  the database could not be opened again
- `_ROWID_` of a table whose primary key is not an integer, or was added after rows. A member that restores a checkpoint
  numbers the rows of such a table again. Where the row id is the primary key, it can be used
- `PREPARE`, whose statement would be compiled once and executed uncounted
- `CREATE SEQUENCE ... BELONGS_TO_TABLE`, which the database writes for itself. A checkpoint does not keep the clause
- a statement that names the sequence the database made for an identity column (`SYSTEM_SEQUENCE_...`), or makes one with
  such a name. The sequence has another name on a member that has restored a checkpoint, so it is not found
- a default, `ON UPDATE` or check of a domain that converts to a domain, the same or another. The domains of a checkpoint
  are in the order of their parents only
- `DB_OBJECT_ID` and `DB_OBJECT_SQL`, also in the genesis. The members number what is in the database differently
- dropping a primary key while a unique or foreign key constraint of the same table uses its index. Drop that constraint
  first, and add it again after

**Refused as too much**, in the genesis too, so that a statement cannot use up the stack of a member or keep it planning:

- a statement nested more than 200 levels, where a query in a query counts for 3
- a statement of more than 1000 levels with its chains (`a + b + c` is 2, `UNION` counts for 3) and the views it reads
- views and derived tables that are planned more than 2000 times. One in the query of another is planned twice each time
  that the other is, so 10 levels of one table in each pass
- joins and conditions that take too much work to plan, which grows with the tables, their indexes and the conditions. A
  join of two hundred tables is possible, thousands are not
- views nested deeper, or taking more to plan, than a statement may. A view is kept as text with a pair of parentheses
  for each operator, so a chain of more than about 100 operators such as `+` is refused in one. A view that exceeds the
  limits because one below it was replaced is invalid until that is changed
- a view whose constant expressions take more than 2 million steps or 32 MB. These are the same in each group, as every member
  compiles the views when it is started. With `FORCE` such a view is made, and is invalid
- a view replaced by one that reads itself, also through others
- statements that execute each other to more than 200 levels: the actions of foreign keys (`ON DELETE CASCADE` along a
  chain of rows), triggers, functions and `EXECUTE IMMEDIATE`. The checks of domains that convert to each other and the `%`
  of a `LIKE` pattern count as levels too
- arrays, rows, JSON and geometry collections inside of each other to more than 100 levels, and as long a chain of domains. JSON that is only
  stored, and not taken apart, can have more
- a transaction of more than 10 million steps. A step is about the work of looking at a row. More is counted for a sort, an
  index, a table in the schema that is changed, and for each 128 characters of a text that a function makes. A row costs one
  more for each 128 characters of the statement, with the views it reads, and for each 512 bytes of its parameters. So a
  report of 400 characters can look at some 2.5 million rows, and one `MERGE` can bring some 4,000 short rows as text; a
  batch of prepared statements has no such limit. The slowest statement we know ends after some 15 seconds on a laptop,
  most within 5, and it takes several times that on a slow machine
- a transaction that collects more than 128 MB: rows of results and groups, written values, and text and bytes that
  functions make. What is let go of again counts too
- a value of more than 1 MB (1,048,576 characters or bytes) that a transaction makes, an array or result as a value of more
  than 16 MB, a number of more than 1,000 digits or zeros, and a format of more than 1,024 characters

All members count the same, also one that has restored a checkpoint, so all refuse the transaction at the same place. What
is over stays over: a script that catches the exception fails nevertheless. The group can have other limits, in its
genesis: `Mutator.senderRules(codeAllowed, steps, bytes)`. The genesis itself may do ten times as much. A change of the
schema that has begun is completed, and refused after it. Each member needs the memory for all this to spare: with 128 MB, all
statements that we know end with a heap of 1 GB. A member that runs out of memory nevertheless stops, and
does not fail the transaction, as the others may have executed it.

What Java code does, in a script, a trigger or an alias, is counted only where it uses the database.

**Refused after the genesis**, unless the group allows it, as this is Java code that runs in the process of every member,
or reaches what is outside of the database and not the same on all members:

- scripts and migrations
- `CREATE ALIAS`, `CREATE TRIGGER`, `CREATE AGGREGATE`, `CREATE LINKED TABLE`, and `CREATE TABLE` with an `ENGINE`
- `SET DATABASE_EVENT_LISTENER` and `SET JAVA_OBJECT_SERIALIZER`
- `LINK_SCHEMA`, which loads a driver and connects to another database
- a result with a Java object, also one inside of an array or a row, as reading it runs the code of its class. The bytes can be stored, and selected with
  `CAST(v AS VARBINARY)`. An application that reads such a column with `getObject` runs that code itself
- the settings `TRACE_LEVEL_FILE`, `TRACE_LEVEL_SYSTEM_OUT` and `TRACE_MAX_FILE_SIZE`
- of `INFORMATION_SCHEMA`, what is not the same on all members: the tables `SESSIONS`, `SESSION_STATE`, `SETTINGS`, `LOCKS`,
  `IN_DOUBT`, `QUERY_STATISTICS` and `COLLATIONS`, and in the others the name of the database (`TABLE_CATALOG` and the like),
  `STORAGE_TYPE` and `LAST_MODIFICATION`. `SELECT *` from a table with such a column is refused too
- functions of the process, the files or the session of a member, or of the name and the numbers its database has:
  `CURRENT_CATALOG`, `DATABASE`, `DATABASE_PATH`, `MEMORY_FREE`, `MEMORY_USED`, `SESSION_ID`, `TRANSACTION_ID`, `LOCK_MODE`,
  `LOCK_TIMEOUT`, `AUTOCOMMIT`, `READONLY`, `DISK_SPACE_USED`, and `ESTIMATED_ENVELOPE`, and
  in the modes of other databases `FROM_UNIXTIME` and `PG_GET_INDEXDEF` and its kind
- `SET` of anything but variables and `BUILTIN_ALIAS_OVERRIDE`, `COLLATION`, `DEFAULT_NULL_ORDERING`,
  `IGNORE_CATALOGS`, `MAX_LENGTH_INPLACE_LOB`, `MODE`, `NON_KEYWORDS`, `REFERENTIAL_INTEGRITY`, `SCHEMA`,
  `SCHEMA_SEARCH_PATH`, `TIME ZONE`, `TRUNCATE_LARGE_LENGTH` and `VARIABLE_BINARY`. The others are of the process, its time
  or its memory
- regular expressions: `REGEXP`, `~` and `!~`, `REGEXP_LIKE`, `REGEXP_REPLACE` and
  `REGEXP_SUBSTR`. One can take for ever, or all of the stack, and cannot be counted. A group that allows them takes that
  risk, and its members must run the same version of Java
- files: `FILE_READ`, `FILE_WRITE`, `CSVREAD`, `CSVWRITE`, `BACKUP TO`, `SCRIPT TO` and `RUNSCRIPT`

Aliases and triggers that the genesis made can be called and dropped by anyone later. A group that needs code after the
genesis says so in its genesis data:

```java
var genesis = CHOAM.toGenesisData(List.of(Mutator.senderRules(true), schemaMigration));
```

The setting is replicated state and is in the checkpoints. It cannot be changed after the genesis. A refused transaction
fails like any other: its sender gets the exception, and the members go on.

## Stored Procedures, Functions, and Triggers

The model provides the definition and execution of user-defined SQL stored procedures, functions, and triggers. These
are
currently limited to Java implementations, although more languages and WASM support is
straightforward to add. Java was chosen as the first implementation because - frankly - it's a shitload more mature
than all the others. Not simply from
a "been around longer" but from a "has standard interfaces for things like SQL." Seriously, it's hard to come up with
these things, and a "bring your own SQL connection library" does not
lend itself well to the issues of SQL state machine replication.

## Deterministic Implementation

Due to the model used for SQL state, it's essential that every node executes the transactions with identical results.
That's how we achieve replicated state across the system.
However, things like TIME and RANDOM make that impossible. So, the underlying H2 database used by this module has been
modified to provide for deterministic SQL execution. Even though
we provide the RANDOM function, we guarantee that the results of these RANDOM function invocations will be identical
across all nodes. Likewise, with TIME and some other functions. This
is accomplished by slight modifications of the underlying H2 database, and the use of block hashes for seeding these
functions. This results in deterministic SQL execution across the system.

Likewise, it's important in the Java stored procedures, functions and triggers to be deterministically executed. This is
not
enforced at the moment.

The `init` of a trigger can run at other times on other members: when the trigger is made, when a member restores a
checkpoint or opens its database, and at the next use after its table, a column of it or its schema was given another
name. So it should only keep what it is told, and leave the reading and writing of tables to `fire`.

## Checkpointing and Bootstrapping

Checkpoints are implemented with H2's _SCRIPT_ command, which dumps the current database state in a form that will
recreate the state of the database. This is compressed and become the checkpoint state
used in CHOAM for bootstrapping nodes. Currently, no facilities are implemented for incremental backup, but it should be
straightforward to implement an incremental scheme. For the future ;)

## Use

```java
SqlStateMachine stateMachine = new SqlStateMachine(
    member.getId(),
    context.getId(),      // of the group: the same on all members
    "jdbc:h2:mem:state",
    new Properties(),
    checkpointDirectory
);

// CHOAM executes the blocks with it, and checkpoints and restores it
RuntimeParameters.Builder runtime = RuntimeParameters.newBuilder()
    .setProcessor(stateMachine.getExecutor())
    .setCheckpointer(stateMachine.getCheckpointer())
    .setRestorer(stateMachine.getBootstrapper());
```

`Mutator` builds the transactions, and `CHOAM.getSession()` submits them. Reads go straight to the database of the member,
through `SqlStateMachine.newConnection()`. The [API reference](../docs/API_REFERENCE.md#sql-state-replicated-database) has
the calls and compiled examples.

## Tests

```bash
./mvnw test -pl sql-state
```

There are no figures for throughput to quote, and no metrics of the module's own.

## More

- [Deterministic SQL state, ADR-0005](../docs/adr/0005-deterministic-sql-state.md)
- [A transaction executes once, ADR-0022](../docs/adr/0022-a-transaction-executes-once.md)
- [CHOAM](../choam/README.md), which orders the transactions
- [Deterministic H2](../h2-deterministic/README.md) and [modified Liquibase](../liquibase-modified/README.md)
