# Delos Model

A node made of the other modules, and unfinished child domains (subdomains in the code).

## Overview

- **Domain**, **ProcessDomain**: a node of the platform. It ties Fireflies, CHOAM, the SQL state machine, Thoth and
  Delphinius together
- **ProcessContainerDomain**: a `ProcessDomain` that hosts subdomains, for several tenants
- **SubDomainHandle**: stops a subdomain that was spawned, and tells its status
- **Portal routing**: Unix domain sockets between a host and its subdomains
- **Delegation gossip**: meant to spread the delegations of the subdomains between hosts. There is no route between
  subdomains of different hosts, so it does not

**Subdomains are unfinished, and work on them has stopped.** A subdomain starts, gets its delegated identifier and
stops. The subdomains of different hosts form no group, so they have no chain and never become active.
[Known issues](../docs/known-issues.md) says why, and what to use for tenants instead. `ProcessDomain` does not depend on
any of this.

## Architecture

### Multi-Tenancy Design

Subdomains are meant to be isolated execution environments with:
- **KERI Identities**: Each subdomain has a delegated KERI identifier
- **Resource Limits**: Figures for heap, native memory, threads, and file descriptors. They are stored, and not enforced
- **Portal Communication**: gRPC over Unix domain sockets for IPC
- **Delegation Gossip**: Anti-entropy gossip for delegation state propagation

### Isolation

- In the process of the host, subdomains are separate `Demesne` instances and share its heap
- In a GraalVM isolate, a subdomain has a heap of its own, still in the process of the host. See [isolates](../isolates/README.md) and
  [ADR-0008](../docs/adr/0008-subdomain-isolation-strategy.md)

No test has measured how many subdomains a host can take, or how fast they start. The numbers in `PerformanceSLA` are
targets.

## Configuration

### Resource Limits

Nothing enforces these, in the process of the host or in an isolate:

```java
var limits = ResourceLimits.newBuilder()
    .setMaxHeapMemoryMB(100)        // 100 MB heap
    .setMaxNativeMemoryMB(200)      // 200 MB native
    .setMaxThreads(50)              // 50 threads
    .setMaxFileDescriptors(10)      // 10 file descriptors
    .build();

var handle = container.spawn(params);
handle.setResourceLimits(limits);
```

### Unix Socket Cleanup

ProcessContainerDomain automatically cleans up Unix domain socket files to prevent stale files from accumulating after crashes.

**Automatic Cleanup:**
- **Startup:** Removes socket files older than 5 minutes from previous crashed instances
- **Normal Shutdown:** Deletes all socket files created by this container
- **Abnormal Termination:** Shutdown hook cleans up on SIGTERM/SIGINT (not SIGKILL)

**Manual Cleanup:**
If socket files accumulate after repeated crashes or SIGKILL:
```bash
# List socket files
ls -lh /path/to/communications/directory/

# Remove all socket files (when container is stopped)
rm -f /path/to/communications/directory/*

# Remove only stale files (older than 5 minutes)
find /path/to/communications/directory/ -type f -mmin +5 -delete
```

## Tests

```bash
./mvnw test -pl model
./mvnw test -Pisolates -pl isolates          # needs GraalVM
```

Several tests of multi-tenancy in `isolates` are disabled.

## References

- **[ADR-0008](../docs/adr/0008-subdomain-isolation-strategy.md)**: Subdomain isolation strategy
- **[ADR-0009](../docs/adr/0009-portal-routing-semantics.md)**: Portal routing design
- **[ADR-0010](../docs/adr/0010-delegation-gossip-protocol.md)**: Delegation gossip protocol
