# What Can Make the Members Differ

All members of a group execute the same SQL, and have to get the same result. This module changes H2 so that they do. H2
is large and was not written for this, so there are limits to what can be promised. The database is a copy of H2 2.2.224
with some classes replaced: see the [README](README.md).

The numbers RISK-001 to RISK-005 are used in the code.

## RISK-001: The Java runtime

The random numbers of a block come from `SHA1PRNG`, seeded with the hash of the block. Runtimes of other vendors need not
have the same algorithm.

- All members have to run the same runtime: vendor and major version
- `SqlStateMachine` checks at its start that `SHA1PRNG` exists and that two instances with one seed agree. It logs the vendor
  and version. It cannot see what the other members run
- CI runs on one runtime, GraalVM for Java 25. Nothing compares runtimes with each other

## RISK-002: The version of H2

Classes of H2 are replaced by changed copies, so another version means making these changes again and looking for new
sources of difference. Fixes of H2, for security too, do not arrive by themselves.

The [README](README.md#moving-to-another-version-of-h2) says how to do it, with `upstream.sh`.

## RISK-003: What has not been looked at

What is known to differ was changed: time, random numbers, generated identifiers, the search for a query plan by the clock, the
size at which a result goes to disk, and hashes that are of the Java process. Most of the code of H2 has not been read for this.
Its less usual features have been looked at least.

The tests compare several copies of the state machine for the basics, migrations, random numbers and query plans:
`MultiReplicaSqlConsensusTest`, `LiquibaseMigrationDeterminismTest`, `RandomDeterminismIntegrationTest` and `QueryPlanTest` in
`sql-state`. The copies run in one process, on one runtime, so they do not show what differs between processes. For the hashes,
`SameOnAllMembersTest` compares with fixed numbers.

## RISK-004: Java code in the database

Functions, triggers and procedures in Java run in the process of the member, without a sandbox: Java has none any more.
They can read the clock, the files and the network, and can stop the process.

- By default such code is accepted in the genesis only. `SenderSql` refuses `CREATE ALIAS`, `CREATE TRIGGER`,
  `CREATE AGGREGATE`, `CREATE LINKED TABLE`, table engines, statements that use files, and `LINK_SCHEMA` after it, and
  `SqlStateMachine` refuses scripts and migrations. `SenderSqlTest` covers both
- A group with `Mutator.senderRules(true)` in its genesis allows it afterwards too, and so trusts all its senders with the
  process of every member
- Whoever writes the code has to see to it that it gives the same result everywhere. The schema of `delphinius` has such
  code in the genesis

## RISK-005: Functions that give different values

`FunctionWhitelist`, in `sql-state`, refuses a `Statement` that calls a function it does not know as safe. The rules that the
database checks for all SQL are in [What a Sender May Do](../sql-state/README.md#what-a-sender-may-do).

H2 itself gives all members the same value for `RANDOM`, `CURRENT_TIMESTAMP` and the like. For migrations, see the
[requirements](../liquibase-modified/DETERMINISM_REQUIREMENTS.md).
