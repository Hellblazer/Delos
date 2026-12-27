# Stereotomy

Stereotomy gives the rest of Delos its identifiers and keys. It is an implementation of
[KERI](https://github.com/decentralized-identity/keri), the Key Event Receipt Infrastructure, loosely based on the
design of the foundation's Java implementation. Events are encoded with Protocol Buffers rather than JSON, so it does not
exchange events with other KERI implementations.

## Ideas

- **Identifier**: made from its first keys, so nobody has to vouch for it. A self-addressing identifier is the digest of
  its inception event.
- **Key events**: an _inception_ makes the identifier. A _rotation_ replaces its keys. An _interaction_ anchors seals
  and leaves the keys as they are.
- **Pre-rotation**: each inception and rotation commits to the digest of the next keys. Somebody who steals the current
  key cannot rotate to keys of their own.
- **KERL**: the log of the key events with their signatures and receipts. It gives the current keys. A key that has been
  rotated out cannot extend it, and there is no grace period.
- **Delegation**: the events of a delegated identifier count only with a seal in the log of its delegator.

The rules for taking an event are in [ADR-0018](../docs/adr/0018-key-history-rules.md), the architecture in
[ADR-0002](../docs/adr/0002-keri-implementation-architecture.md).

## Use

```java
// In-memory key store and KERL, for tests
var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
Stereotomy stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, new SecureRandom());

ControlledIdentifier<SelfAddressingIdentifier> identifier = stereotomy.newIdentifier();
identifier.rotate();
Signer signer = identifier.getSigner();
```

More is in the [API reference](../docs/API_REFERENCE.md#stereotomy-keri-identity).

### Key stores

| Class | Keeps the keys |
|-------|----------------|
| `MemKeyStore` | In memory |
| `JksKeyStore` | In a Java `KeyStore`, in memory unless somebody saves it |
| `FileKeyStore` | In a Java `KeyStore` that is written to its file with every change. One process at a time |

There is no support for hardware security modules. Another store can implement `StereotomyKeyStore`.

If an older copy of a `FileKeyStore` is put back, the events recorded since that copy are dropped at the next key change.

### Logs

| Class | Keeps the events |
|-------|------------------|
| `MemKERL` | In memory |
| `UniKERLDirect`, `UniKERLDirectPooled` | In a database |
| `CachingKERL` | A cache before another log |
| `KerlDHT`, in [thoth](../thoth/README.md) | Spread over the members of a group |

Nothing rotates keys on a schedule: the application calls `rotate()`.

## Tests and security

```bash
./mvnw test -pl stereotomy
```

[docs/THREAT_MODEL.md](docs/THREAT_MODEL.md) describes the threats that were looked at. No one outside the project has
audited the module.
