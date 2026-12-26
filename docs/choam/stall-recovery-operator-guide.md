# CHOAM Stall Recovery - Operator Guide

## Overview

CHOAM consensus can stall when the block processor experiences consecutive empty polls, indicating blocks are not being produced or consumed. This guide explains how a node detects and diagnoses a stall, and what an operator does with a stalled node.

**No stall is recovered automatically today.** A node detects a stall, names a likely cause and logs that the stall is unresolved. The recovery strategies call `CHOAM.recover`, which synchronizes only a node that has no state and refuses one that has processed a block. A stalled node catches up by itself only if the blocks it lacks reach it by gossip, which the other members stop sending once those blocks have aged out of their gossip buffers. Otherwise it needs [a restart](#a-stalled-node).

**Target Audience**: DevOps, SREs, System Administrators
**Version**: 1.1.0
**Last Updated**: 2026-12-24

---

## Table of Contents

1. [What is a Stall?](#what-is-a-stall)
2. [Stall Causes](#stall-causes)
3. [Detection](#detection)
4. [Recovery Strategies](#recovery-strategies)
5. [Monitoring](#monitoring)
6. [Troubleshooting](#troubleshooting)
7. [Configuration](#configuration)
8. [Emergency Procedures](#emergency-procedures)

---

## What is a Stall?

A **stall** occurs when the CHOAM block processor polls for new blocks but receives empty results consecutively, indicating consensus has stopped making progress.

**Stall Criteria**:
- **Empty Poll Count**: 10 consecutive empty polls (the constant `BlockProcessorImpl.MAX_EMPTY_POLLS`)
- **Duration**: about 6 seconds, at 600 ms a poll
- **Blocks that wait**: a node that holds later blocks and lacks the one below them is stalled as well
- **Impact**: this node processes no blocks. The other members may be making progress

Once reported, a stall lasts until a block advances the head, and is reported once.

**An idle group is not stalled.** The committee makes a block only when there is something to put in it. Empty polls do not count while all of these hold:
- the node has processed a block, and holds none that waits for another
- no transaction submitted through this node is outstanding
- in the last 3 gossip rounds the node has exchanged gossip with more distinct members than can be faulty (more than f)

An idle node can have missed a block all the same: members gossip a block for a limited number of rounds, and a node that was out of contact for these does not hear of it. So a node that has been idle for about 6 seconds asks the other members for a later block, less and less often, down to once in 10 seconds. It logs `Found: <n> blocks after: <height>` when they have one.

A larger group of members that is cut off together, with more than f + 1 members but too few to make blocks, is therefore not reported until one of them has a transaction outstanding.

**Detection Log Example**:
```
WARN  Consumer stall detected: 10 empty polls (~5 seconds) pending: 0 on: <member>
WARN  Stall detected: 10 empty polls, last height: 1523, duration: PT6S on: <member>
```

---

## Stall Causes

A stall is given one of three causes:

### 1. PARTITION (Network Partition)

**Diagnosis**: some member has not answered gossip more than 3 times in a row, and in its last 3 gossip rounds the node has exchanged gossip with no more members than can be faulty. One member that is down is not a partition.

**Symptoms**:
- Network connectivity lost to most of the members
- Logs show: `Stall diagnosed as PARTITION: out of reach: [...] reached: [...]`

**Root Causes**:
- Network outage or partition
- Switch/router failure
- Firewall misconfiguration
- DNS resolution failure

**Recovery**: none for a node that has processed a block. `ReconnectRecovery` logs `Partition recovery failed, stall at height: ... is unresolved`. It does not watch for the partition to heal, and does not fetch the blocks missed.

**Manual Intervention**:
1. Verify network connectivity: `ping <peer-ip>`
2. Check firewall rules: `iptables -L` or `firewall-cmd --list-all`
3. Verify DNS: `nslookup <peer-hostname>`
4. Restart networking if needed: `systemctl restart network`
5. When the network is back, check whether the node advances. If not, see [A Stalled Node](#a-stalled-node)

---

### 2. CONSENSUS_SLOW (No Other Cause Found)

**Diagnosis**: neither of the others. The node reaches enough members, and a block is due that does not arrive. Consensus is slow or has stopped, or this node has missed a block. The participation rate is not measured yet, and is logged as `unknown`.

**Symptoms**:
- Transactions submitted through this node do not complete, or it holds blocks that wait for an earlier one (`pending:` in the log is not 0)
- Logs show: `Stall diagnosed as CONSENSUS_SLOW, no other cause found: participationRate=unknown`

**Root Causes**:
- This node missed a block while it was cut off or overloaded
- High CPU/memory pressure on validators
- Database I/O bottleneck
- Slow network latency
- Insufficient validator resources
- Transaction backlog

**Recovery**: none for a node that has processed a block. `ResyncRecovery` logs `Resync recovery failed, stall at height: ... is unresolved`. It does not fetch the blocks missed. After 3 such failures in a row its circuit breaker opens, and for 5 minutes it logs `Resync recovery aborted: circuit breaker OPEN` instead.

**Manual Intervention**:

First compare the height of this node with that of the others. If they are ahead, see [A Stalled Node](#a-stalled-node). If all have stopped at one height:
1. Check resource utilization: `top`, `free -h`, `iostat`
2. Verify database health: Check H2 lock contention, disk space
3. Monitor network latency: `ping -c 100 <peer>` (check avg/max)
4. Scale resources if needed: Increase CPU/memory allocation
5. Clear transaction backlog: Review pending transactions

---

### 3. BYZANTINE (Byzantine Behavior)

**Not diagnosed today.** Nothing supplies the diagnostics with signature failures or timing anomalies yet, so no stall is given this cause. What follows applies once something does.

**Diagnosis**: Byzantine indicators exceed thresholds:
- Signature failure rate >5% (5 minute window), OR
- Timing anomaly rate >10% (5 minute window)

**Symptoms**:
- Invalid signatures detected
- Timing anomalies in state transitions
- Equivocation or fork detection
- Logs show: `Stall diagnosed as BYZANTINE: signatureFailureRate=8%, timingAnomalyRate=2%`

**Root Causes**:
- Malicious node in committee
- Compromised validator
- Software bug causing invalid behavior
- Clock skew >500ms (causes timing violations)

**Recovery**: none. `ViewChangeRecovery` logs the incident, and that the stall is unresolved. It does not propose a view change.

**Manual Intervention**:
1. **Immediate**: Isolate suspected Byzantine node from network
2. Check clock synchronization: `ntpq -p` (ensure offset <100ms)
3. Review forensic logs: Search for "BYZANTINE INCIDENT DETECTED"
4. Verify signatures manually if possible
5. **Critical**: Do NOT restart Byzantine node - preserve state for forensics
6. Contact security team for incident analysis
7. Backup logs and state for post-mortem

---

## Detection

### Automatic Detection

Stall detection runs continuously in the block processor:

```java
// Automatic stall detection in BlockProcessorImpl
if (emptyPollCount == MAX_EMPTY_POLLS) {
    var event = new StallDetectedEvent(lastHeight, stallDuration, emptyPollCount, context);
    stallListener.accept(event);  // Triggers CHOAM.handleStallDetected()
}
```

**Detection Flow**:
```
BlockProcessor polls for blocks
  ↓ (empty poll, and a block may be due)
emptyPollCount++
  ↓ (count == 10)
StallDetectedEvent emitted
  ↓
StallDiagnostics.diagnose()
  ├─ Check Byzantine indicators (highest priority)
  ├─ Check partition indicators
  └─ Default to CONSENSUS_SLOW
  ↓
StallRecoveryStrategy selected
  ↓
Strategy logs that the stall is unresolved
```

### Manual Detection

Check for stalls manually:

```bash
# 1. Check for stalls
grep "Consumer stall detected\|Consumer still stalled" choam.log

# 2. Check the cause given, and that it is unresolved
grep "Stall diagnosed as\|is unresolved" choam.log
```

---

## Recovery Strategies

### Circuit Breaker Protection

**ResyncRecovery** uses a circuit breaker so that it does not go on attempting a recovery that fails. Each node has one breaker, which counts failures from one stall to the next. Since every recovery of a node with state is refused today, the third stall opens it. The breaker opening adds nothing to the diagnosis: the stalls before it were unresolved as well.

**States**:
- **CLOSED**: Normal operation, recovery attempts proceed
- **OPEN**: Circuit tripped (3 consecutive failures), no recovery is attempted for 5 minutes
- **HALF_OPEN**: Testing recovery after timeout, single attempt allowed

**Configuration**:
```java
// Circuit breaker defaults (ResyncRecovery)
Failure threshold: 3 consecutive failures
Reset timeout: 5 minutes
Half-open test: Single recovery attempt
```

**Circuit Breaker Logs**:
```
INFO  CircuitBreaker - Circuit breaker transitioning OPEN → HALF_OPEN (reset timeout elapsed)
WARN  CircuitBreaker - Circuit breaker failure threshold reached (3/3), transitioning CLOSED → OPEN
INFO  CircuitBreaker - Circuit breaker test request succeeded, transitioning HALF_OPEN → CLOSED
```

**Manual Circuit Breaker Reset**:

There is no need for one: the breaker allows a test request after 5 minutes, and its state is not kept over a restart.

---

## Monitoring

### Metrics

CHOAM counts the diagnoses in a registry of its own that is not exported. No stall metric can be scraped today, and alerts have to come from the logs. The counters are:

```
choam.stall.diagnosis.partition
choam.stall.diagnosis.consensus_slow
choam.stall.diagnosis.byzantine
```

### Log Monitoring

**Key Log Patterns**:

```bash
# Stall detection
grep "Stall detected:" choam.log

# Diagnosis results
grep "Stall diagnosed as" choam.log

# Stalls that need an operator
grep "is unresolved\|recovery aborted\|Byzantine stall unresolved" choam.log

# Circuit breaker events
grep "Circuit breaker" choam.log
```

**Alerting**: alert on `is unresolved` and on `recovery aborted`. A stall is reported once, so one line is enough to raise the alert. `Consumer still stalled` repeats every 3 seconds for as long as the stall lasts.

---

## Troubleshooting

### A Stalled Node

**Symptom**: `Stall detected` on one node, while others make progress

1. Restore its connectivity, if the cause is PARTITION.
2. Compare its height with that of the other members. The blocks it lacks may still arrive by gossip; if its height advances, there is nothing more to do.
3. If it does not, restart the process. `CHOAM.recover` serves a node that starts: it takes a block that another member gossips as its anchor, and fetches the chain below it, from the latest checkpoint if there is one and from genesis if not. Look for `Synchronized, resuming view` in its log.

A node that cannot use the block it took as its anchor says `Cannot synchronize from anchor`, and takes the next that it is sent. Anyone can gossip a made-up block, so one such line is no reason to act. If the line comes back for every block, the members cannot supply the chain below them: look for `No member has the certifications of` in the same entry, which names the heights. The node waits, and does not stop itself.

**Known gap**: a node that starts with the block store of an earlier run takes the checkpoint that the others offer, provided their genesis block is the one it has stored. What its state machine still holds from the earlier run is for the state machine to deal with when it restores the checkpoint. Do not remove a store without a copy of it, and never from more than one member at a time.

### Repeated Stalls

**Symptom**: Stalls recur every few minutes. A stall is reported again only if a block has advanced the head since

**Diagnosis**:
1. Check stall cause pattern: `grep "Stall diagnosed as" choam.log | tail -50`
2. If all PARTITION: Network instability
3. If all CONSENSUS_SLOW: Resource exhaustion, a configuration issue, or a group that makes no blocks for its transactions
4. If mixed: Multiple root causes (investigate each)

**Resolution**:
- **Partition**: Fix network stability (see Network Partition below)
- **Consensus Slow**: Increase resources or tune configuration
- **Mixed**: Address each root cause independently

### Network Partition

**Symptom**: Frequent PARTITION stalls

**Diagnosis**:
```bash
# Check network connectivity to all peers
for peer in peer1 peer2 peer3; do
  ping -c 10 $peer | tail -3
done

# Check packet loss
mtr --report <peer-ip>

# Verify firewall rules
iptables -L -n | grep <peer-ip>
```

**Resolution**:
1. Fix network routing/switching issues
2. Verify firewall allows CHOAM ports (check `params.communications()` config)
3. Check for asymmetric routing
4. Verify MTU settings consistent across cluster

### Resource Exhaustion

**Symptom**: Frequent CONSENSUS_SLOW stalls, high CPU/memory/IO

**Diagnosis**:
```bash
# CPU usage
top -b -n 1 | grep java

# Memory usage
free -h
jmap -heap <java-pid>

# Disk I/O
iostat -x 1 10

# JVM GC activity
jstat -gc <java-pid> 1000
```

**Resolution**:
1. Increase JVM heap: `-Xmx` parameter
2. Tune GC settings: Consider G1GC or ZGC
3. Add CPU cores or scale to larger instance
4. Optimize database: Add indexes, vacuum H2, check disk space
5. Reduce transaction rate if possible

### Circuit Breaker Stuck OPEN

**Symptom**: logs show `Resync recovery aborted: circuit breaker OPEN`

**Diagnosis**:
```bash
# Check when it opened
grep "transitioning CLOSED → OPEN" choam.log | tail -1
```

**Resolution**:
- This node has stalled at least 4 times, and none of the stalls was recovered. Find out why it stalls (see Repeated Stalls)
- Do not wait for the breaker to close. No recovery works on a node with state, open or closed

---

## Configuration

### Stall Detection Thresholds

The thresholds are constructor arguments of `StallDiagnostics`. `CHOAM` uses the defaults, and no parameter changes them:

```java
// StallDiagnostics.Thresholds (defaults)
var thresholds = new StallDiagnostics.Thresholds(
    3,      // PARTITION: heartbeat failures (default: 3)
    0.5,    // not in use
    0.05,   // BYZANTINE: signature failure rate (default: 5%)
    0.1,    // BYZANTINE: timing anomaly rate (default: 10%)
    Duration.ofSeconds(30),  // PARTITION window (default: 30s)
    Duration.ofMinutes(1),   // not in use
    Duration.ofMinutes(5)    // BYZANTINE window (default: 5min)
);

// Pass to StallDiagnostics
var diagnostics = new StallDiagnostics(
    context, communications, bftValidator, thresholds, metrics);
```

### Circuit Breaker Tuning

Circuit breaker configuration is hardcoded in `ResyncRecovery` (future: make configurable):

```java
// Current: ResyncRecovery circuit breaker
Failure threshold: 3
Reset timeout: 5 minutes

// To change: Modify ResyncRecovery constructor (requires code change)
```

---

## Emergency Procedures

### Byzantine Node Isolation

**Trigger**: evidence that a member is Byzantine. A BYZANTINE stall is not diagnosed today

**Immediate Actions**:

1. **Identify Byzantine node** from forensic logs:
```bash
grep "BYZANTINE INCIDENT DETECTED" choam.log -A 30
```

2. **Isolate node from network** (prevent further damage):
```bash
# Block node IP at firewall (IMMEDIATE)
iptables -A INPUT -s <byzantine-node-ip> -j DROP
iptables -A OUTPUT -d <byzantine-node-ip> -j DROP

# OR remove from DNS/load balancer
```

3. **DO NOT restart Byzantine node** - preserve state for forensics

4. **Capture forensic evidence**:
```bash
# Backup logs
cp choam.log choam-byzantine-$(date +%Y%m%d-%H%M%S).log

# Capture JVM state
jstack <java-pid> > byzantine-threads.txt
jmap -heap <java-pid> > byzantine-heap.txt

# Capture network state
netstat -an > byzantine-network.txt
```

5. **Notify security team** with:
   - Node ID (from logs)
   - Timestamp of detection
   - Forensic log file
   - Violation type (signature/timing/equivocation)

6. **Monitor remaining nodes** for consensus recovery

### Complete Cluster Stall

**Trigger**: All nodes stalled simultaneously

**Diagnosis**:
```bash
# Check if ALL nodes see stalls
for node in node1 node2 node3 node4; do
  ssh $node "tail -20 /var/log/choam.log | grep 'Stall detected'"
done
```

**Recovery**:

1. **Check cluster-wide issues**:
   - Network partition (split-brain)
   - NTP sync failure (clock skew)
   - Shared infrastructure failure (DB, storage)

2. **If majority partition available** (≥2f+1 nodes):
   - The majority goes on making blocks, or starts to once its members reach each other
   - No node resynchronizes itself. Compare heights, and handle each node that stays behind as [A Stalled Node](#a-stalled-node)

3. **If NO majority partition** (Byzantine fault tolerance lost):
   - **CRITICAL**: Manual intervention required
   - Restore network connectivity FIRST
   - Once a majority is available, check that the height advances when a transaction is submitted
   - Handle each node that stays behind as [A Stalled Node](#a-stalled-node)

4. **Manual restart procedure**, for nodes that stay behind. Never restart all of them at once: a node that starts needs a block from one that is running.
```bash
# Restart nodes in sequence (one at a time, wait for sync)
systemctl restart choam-node

# Verify sync before restarting next
tail -f /var/log/choam.log | grep "Synchronized, resuming"
```

---

## Performance SLAs

**Target SLAs** (under normal conditions):

| Metric | Target (p95) | Critical Threshold |
|--------|-------------|-------------------|
| Stall Detection Latency | <5s | >10s |
| Recovery Latency | <30s | >60s |
| Recovery Success Rate | >90% | <80% |
| False Positive Rate | <1% | >5% |

These are goals, and nothing measures them. A stall is reported after about 6 seconds, which misses the first target. There is no automatic recovery, so the two recovery rows are not met.

**Monitoring**:
- Track actual vs target in monitoring dashboard
- Alert if SLAs breached consistently
- Investigate root cause if critical thresholds exceeded

---

## Best Practices

1. **Proactive Monitoring**: Set up log alerts for unresolved stalls
2. **Regular Health Checks**: Compare the heights of the members
3. **Resource Headroom**: Maintain 30% CPU/memory/disk headroom
4. **Clock Synchronization**: Use NTP, ensure <100ms offset across cluster
5. **Network Stability**: Monitor packet loss, latency spikes
6. **Forensic Logging**: Retain logs for ≥7 days for incident analysis
7. **Regular Testing**: Simulate partitions/failures in staging environment
8. **Byzantine Preparedness**: Have incident response plan ready
9. **Capacity Planning**: Scale before reaching 70% resource utilization
10. **Version Consistency**: Ensure all nodes run same CHOAM version

---

## Support

**For issues not covered in this guide**:

1. Check project documentation: `/docs/choam/`
2. Review source code: `choam/src/main/java/com/hellblazer/delos/choam/support/`
3. Search logs: `grep -r "ERROR\|WARN" /var/log/choam/`
4. File GitHub issue: https://github.com/Hellblazer/Delos/issues

**Include in bug reports**:
- CHOAM version
- JVM version and platform
- Cluster size and topology
- Stall logs (last 100 lines)
- Recovery attempt logs
- Metrics screenshots (if available)
- Steps to reproduce

---

## Appendix

### Log Levels

Recommended log levels for stall recovery:

```properties
# log4j.properties or logback.xml
com.hellblazer.delos.choam.support.StallDiagnostics=INFO
com.hellblazer.delos.choam.support.CircuitBreaker=INFO
com.hellblazer.delos.choam.support.StallRecoveryStrategy=INFO
com.hellblazer.delos.choam.support.BlockProcessorImpl=INFO
com.hellblazer.delos.choam.CHOAM=INFO

# For troubleshooting, set to DEBUG
com.hellblazer.delos.choam.support.StallDiagnostics=DEBUG
```

### Related Documentation

- [CHOAM State Validation - Operator Guide](state-validation-operator-guide.md)
- [CHOAM State Validation - Developer Guide](state-validation-developer-guide.md)
- [CHOAM Architecture](../../README.md)
- [Fireflies Membership](../../fireflies/README.md)
- [Ethereal Consensus](../../ethereal/README.md)

---

**Document Version**: 1.1.0
**Last Updated**: 2026-12-24
**Maintained By**: CHOAM Team
