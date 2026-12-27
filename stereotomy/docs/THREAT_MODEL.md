# Stereotomy Security Threat Model

**Document Version:** 1.0
**Date:** 2026-01-06
**Bead Reference:** Delos-dqq
**Status:** Corrected in December 2026

An analysis by the project itself, of January 2026. Nobody outside has audited the code, and nobody runs it in production. The
rules for key event logs have changed since: they are in [ADR-0018](../../docs/adr/0018-key-history-rules.md), and the
[README](../README.md) has the classes of today.

## Executive Summary

The Stereotomy module provides decentralized identity management and key event receipt infrastructure (KERI) for Delos, serving as the cryptographic foundation for all consensus, membership, and state machine layers. This document looks at six security questions and what was done about them.

**Vulnerability Status:**
- **6 critical considerations investigated** during Phase 0-3 remediation
- **4 changed** in the code, with tests
- **2 validated as intentional** KERI protocol design properties (not exploitable)

**Key Findings:**
- The race conditions and the partial commits that were found are fixed
- An event is appended to the database in one transaction
- The password of a key store is cleared after use. Private keys are in memory while they are used

---

## 1. Architecture Overview

### 1.1 Module Components

```
Stereotomy (KERI Implementation)
├── Identity Management
│   ├── KeyState (immutable identity state)
│   ├── KeyStateVerifier (validates key event signatures)
│   └── KeyEventProcessor (applies events to state)
├── Storage Backends
│   ├── KERL (Key Event Receipt Log)
│   │   ├── MemKERL (in-memory, concurrent)
│   │   └── UniKERL (persistent H2 database)
│   └── KeyState Store
│       ├── MemKeyStore (in-memory)
│       └── JksKeyStore (persistent Java keystore)
├── Cryptography
│   ├── SignatureAlgorithm (Ed25519, Ed448)
│   ├── Digest algorithms (SHA-256, Blake3)
│   └── KeyConfigurationDigester (XOR-based membership)
└── Integration Points
    ├── Fireflies (identity signing, accusations)
    ├── CHOAM (transaction signing)
    ├── Thoth (key distribution)
    └── Gorgoneion (attestation)
```

### 1.2 KERI Protocol Elements

| Element | Role | Security Impact |
|---------|------|-----------------|
| **SAI (Self-Addressing Identifier)** | Identity derived from inception event | Proves identifier ownership without signatures |
| **Inception Event** | Initial key event establishing identity | Foundation for all subsequent operations |
| **Rotation Event** | Establishes new keys and witnesses | Implements key rotation and recovery |
| **Interaction Event** | Endorses external data | Extends identity to arbitrary operations |
| **Witness** | External verifier of key events | Provides decentralized accountability |
| **KERL (Key Event Receipt Log)** | Append-only log of all events | Enables non-repudiation and recovery |

### 1.3 Key Lifecycle

| Phase | Operation | Persistence | Security |
|-------|-----------|--------------|----------|
| **Generation** | Create seed, derive keys | `JksKeyStore`, `FileKeyStore` (encrypted) | Private keys are in memory while in use |
| **Inception** | Create initial KERI event | MemKERL + UniKERL | Transactional write, atomic state update |
| **Active Use** | Sign messages, process events | KeyState (immutable) | Read-heavy, concurrent access safe |
| **Rotation** | Establish new key material | KERL append + state update | Transactional, fails entirely or succeeds |
| **Revocation** | Invalidate keys via event | KERL append | Cannot be undone (non-repudiation) |

---

## 2. Threat Model

### 2.1 Adversary Capabilities

| Adversary Type | Capabilities | Relevant Attacks |
|---|---|---|
| **Network Attacker** | Passive eavesdropping, active MITM | Event replay, signature forgery, state confusion |
| **Malicious Peer** | Participates in protocol, sends crafted events | Invalid events, false accusations, view hijacking |
| **Concurrent Attacker** | Exploits race conditions in implementation | Data corruption, inconsistent state, key leakage |
| **Database Attacker** | Direct database access, partial corruption | Inconsistent transaction boundaries, state rollback |
| **Side-Channel Attacker** | Timing measurements, power analysis | Not defended against |
| **Cryptanalytic Attacker** | Unbounded computation (theoretical) | Signature forgery, key recovery via EdDSA weakness |

### 2.2 Assets Under Protection

| Asset | Description | Security Property |
|---|---|---|
| **Private Keys** | Ed25519/Ed448 signing keys (seed) | Confidentiality |
| **Key Event Receipt Log** | Append-only log of all identity events | Integrity (tamper-detection) |
| **Current Key State** | Active keys, witnesses, configuration | Freshness (immunity to rollback) |
| **Database Integrity** | H2 transaction boundaries, consistency | Atomicity (all-or-nothing commitment) |
| **Identity Continuity** | Unbroken chain of events from inception | Non-repudiation (no denial of actions) |

### 2.3 Security Goals

| Goal | Description | Mechanism |
|---|---|---|
| **Authentication** | Verify identity of key event signers | EdDSA signatures on all events |
| **Integrity** | Detect tampering with events or state | Cryptographic hashes, signatures |
| **Consistency** | Maintain valid state transitions | KeyStateVerifier validates all events |
| **Confidentiality** | Protect private key material | Encrypted storage |
| **Non-Repudiation** | Prevent denial of actions | Append-only KERL, permanent record |
| **Availability** | Prevent DoS via locking or corruption | Per-identifier locks, transactional boundaries |

---

## 3. Vulnerability Analysis

### 3.1 CRIT-1: XOR Order Independence (INTENTIONAL DESIGN)

**Status:** ✓ INTENTIONAL DESIGN - NOT A VULNERABILITY

**Description:** The `KeyConfigurationDigester` uses XOR to combine hashes from member configurations. XOR's commutativity means the order of hashes doesn't affect the final result.

**Current Status:** ✓ Working as designed, no fix needed

**Test Coverage:** Verified in `KeyConfigurationDigesterTest.java` with two and three keys, and in all permutations

---

### 3.2 CRIT-2: MemKERL Race Condition (FIXED)

**Status:** ✅ FIXED - Per-identifier locking prevents concurrent corruption

**Description:** MemKERL stores per-identifier append-only logs. Concurrent threads appending to the same identifier could cause interleaved writes and log corruption.

**Fix Applied:** Per-identifier ReentrantLock map prevents concurrent access to same identifier while allowing parallel access to different identifiers.

**Tests:** `MemKERLConcurrencySecurityTest`, which rotates the keys of one identifier from several threads and compares the log

---

### 3.3 CRIT-3: Inception Event Signature Verification (INTENTIONAL KERI PROTOCOL)

**Status:** ✓ INTENTIONAL DESIGN - Self-Addressing Identifier (SAI) validation

**Description:** KERI inception events are signed with the key they're introducing. The identifier (SAI) is derived from event contents, proving both that this key was used and that the contents are canonical.

**Current Status:** ✓ Implemented correctly per KERI specification

**Code and tests:** `KeyEventProcessor`, `EventAdmissionTest`

---

### 3.4 CRIT-4: UniKERL Transaction Boundaries (FIXED)

**Status:** ✅ FIXED - Explicit H2 transaction wrapping prevents partial commits

**Description:** Concurrent commits could partially succeed, leaving database in inconsistent state (event inserted but state not updated).

**Fix Applied:** Explicit H2 transaction wrapper ensures all-or-nothing semantics - either both the event insert and state update succeed, or both rollback.

**Code and tests:** `UniKERL.append`, `UniKERLTransactionSecurityTest`

---

### 3.5 CRIT-5: State Transition Atomicity (ADDRESSED BY CRIT-2)

**Status:** ✅ FIXED - Addressed by CRIT-2 concurrent locking + immutable KeyState pattern

**Description:** KeyState transitions must be atomic and visible to all threads.

**Fix Applied:** Two-pronged approach:
1. Per-identifier locking (CRIT-2) serializes access to same identifier
2. Immutable KeyState pattern ensures atomic reference assignment under JMM

**Architectural Benefits:** Multiple readers can safely share same KeyState; only writers (rotations) need synchronization.

**Test Coverage:** Covered by CRIT-2 tests and KeyState immutability tests

---

### 3.6 CRIT-6: Key Material Exposure (IN PART)

**Status:** The password of the key store is cleared. Private keys are not

**Description:** Private key material kept in memory can be recovered from heap dumps if not explicitly zeroized.

**What was done:**
1. `JksKeyStore` clears its copy of the password after each use
2. `MemKeyStore` asks a key that is removed to destroy itself. Many implementations of private keys can't, and then the
   key stays until the garbage collector takes it

So whoever can read the memory of the process, or a dump of it, can find private keys. `JksKeyStore` keeps some in a cache.

**Tests:** `KeyMaterialSecurityTest`, which covers the handling of the password

---

## 4. Attack Vector Analysis

### 4.1 Identity Forgery Attacks
**Defense Layers:** SAI uniqueness (CRIT-3), Witness validation, Non-repudiation via KERL

### 4.2 Event Manipulation Attacks
**Defense Layers:** Hash binding, Signature verification, Append-only log

### 4.3 Concurrency Exploitation
**Defense Layers:** Per-identifier locking (CRIT-2), Transactional boundaries (CRIT-4), Immutable KeyState (CRIT-5)

### 4.4 Persistence Attacks
**Defense Layers:** Transaction wrapping (CRIT-4), Consistency checks, Append-only KERL

### 4.5 Key Extraction Attacks
**Defense Layers:** Encrypted key stores
**Residual Risk:** Whoever can read the memory of the process can take the keys. There is no support for hardware security modules

---

## 5. Mitigations and Controls

### 5.1 What Is There

- ✅ Per-identifier synchronization via ReentrantLock
- ✅ Transactional boundaries via H2 dsl.transaction()
- ✅ Immutable key state with final fields
- ✅ Clearing of key store passwords via Arrays.fill()
- ✅ SAI validation via hash-based identifier derivation
- ✅ Signature verification via Ed25519/Ed448

### 5.2 Operational Recommendations

| Recommendation | Priority |
|---|---|
| **Use an encrypted key store with a password of its own** | HIGH |
| **Restrict database file permissions** | HIGH |
| **Run identity operations on isolated VMs** | HIGH |
| **Implement key rotation periodically** | MEDIUM |
| **Validate witness attestations** | MEDIUM |

---

## 6. Tests

```bash
./mvnw test -pl stereotomy -Dtest=*SecurityTest
```

---

## 7. References

### KERI Specification
- [KERI: Key Event Receipt Infrastructure](https://github.com/decentralized-identity/keri)
- [KERI White Paper](https://github.com/decentralized-identity/keri/blob/main/docs/KERI_WP_20210612.pdf)

### Cryptographic Standards
- RFC 8032: Edwards-Curve Digital Signature Algorithm (EdDSA)
- RFC 7748: Elliptic Curves for Security (X25519, X448)
- FIPS 186-5: Digital Signature Standard (DSS)

### Related Delos Documentation
- ADR-0002: KERI Implementation Architecture (Stereotomy)
- `cryptography/docs/ED25519_X25519_SECURITY_ANALYSIS.md`

---

## Summary

Of the six questions, two are properties of the design, three led to fixes, and for the last, keys in memory, only the handling of
the password changed.
