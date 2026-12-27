# Known Issues

What is known not to work, or to work in part. Faults that are fixed are in the git history.

Delos as a whole is a hobby project that nobody runs in production. No part of it is declared ready for that.

## Child domains are unfinished

Work on them has stopped (December 2026). The code stays, and nothing else depends on it. This is about
`ProcessContainerDomain`, `DelegatedDomain` and the `demesnes` in `model`, and about `isolates`. The code also calls them
subdomains (Delos-w26i, Delos-ejzt).

- **Issue**: A subdomain starts, gets its delegated identifier and stops. It is told neither who founds its group nor
  who the other members are, and calls between subdomains of different hosts are not routed. So it has no chain: it
  never becomes active. After a restart of its host it has a new identifier
- **Impact**: No tenant can have a group of child domains
- **Why it stopped**: A child runs in the process of its host, also in a GraalVM isolate. The host carries its traffic
  and can read its memory, its keys included, so a child is no safer than its host. `ResourceLimits` are stored and not enforced.
  Many small groups are also weaker than one large one, as fewer bad hosts are enough for a majority in one of them
- **Instead**:
  - Tenants that trust the operator, and are many or small: one group, with a schema for each tenant. The schemas keep
    the data in order, they do not protect it: whoever may submit transactions can write in all of them. So the
    application has to check who may do what before it submits. [multi-tenant-demo](../examples/multi-tenant-demo/README.md)
    shows the layout of the data
  - Tenants that do not trust each other: a `ProcessDomain` for each in a process or container of its own, where the
    operating system separates them and limits what they use. Each such tenant needs a group of its own, of at least
    four of these to withstand a faulty one. No example does this yet

## Event loop shutdown logging

Open (Delos-773l). At a normal shutdown, `ProcessContainerDomain` can log "did not shutdown" though it has. Ignore it.

## Limits by design

**A delegator that contradicts itself** (accepted 2026-12-26): if a delegator seals a rotation of its delegate, seals another in its place, and then seals a follower of the first, members can keep different logs of that delegate, and of identifiers that it has delegated in turn. No others are affected. See [ADR-0018](adr/0018-key-history-rules.md).

**No rolling upgrade.** All members change version together, with empty stores. See
[changing the version](UPGRADE_PROCEDURES.md).

## Build Warnings

### Protobuf sun.misc.Unsafe Deprecation

**Status**: ⚠️ Upstream issue (Google protobuf-java)

**Warning Message**:
```
WARNING: A terminally deprecated method in sun.misc.Unsafe has been called
WARNING: sun.misc.Unsafe::arrayBaseOffset has been called by com.google.protobuf.UnsafeUtil$MemoryAccessor
WARNING: sun.misc.Unsafe::arrayBaseOffset will be removed in a future release
```

**Impact**: Cosmetic only - no functional impact
- Warning appears during test execution
- Google's protobuf-java 4.28.2 uses deprecated sun.misc.Unsafe API
- Will need protobuf-java upgrade when JDK removes sun.misc.Unsafe

**Workaround**: None needed - warning can be safely ignored

**Fix**:
- Waiting for Google to update protobuf-java to use VarHandle or MethodHandles
- Monitor https://github.com/protocolbuffers/protobuf/issues for resolution
- Attempted upgrade to 4.33.5 (2026-02-15) but caused test timeouts - staying with 4.28.2 until compatibility verified

**Related**:
- JEP 471: Deprecate sun.misc.Unsafe for Removal
- Dependency: com.google.protobuf:protobuf-java:4.28.2

## Reporting an issue

At https://github.com/Hellblazer/Delos/issues, with the module, the version, and how to reproduce it.
