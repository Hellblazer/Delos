# Cryptographic Algorithms

What Delos uses, and for what. The primitives come from the JDK, from Bouncy Castle, and for BLS from Teku's library. Delos
has no cryptography of its own invention below the protocols, and nobody outside the project has audited how it uses them.

| Kind | Default | Others | Used for |
|------|---------|--------|----------|
| Signatures | Ed25519 | Ed448 | Key events, membership notes and votes, units, blocks, transactions |
| Aggregated signatures | BLS12-381 | | The values in the votes of Ethereal, witness receipts |
| Digests | BLAKE2b-256 | BLAKE2s, BLAKE3, SHA-2, SHA-3 | Identifiers, blocks, views, places on the rings |
| Key agreement | X25519 | X448 | `EncryptionAlgorithm`, for keys that are not for signing |
| Transport | TLS 1.3 | | Everything between members |

`DigestAlgorithm`, `SignatureAlgorithm` and `EncryptionAlgorithm` list them. Digests, signatures and keys carry the code of
their algorithm, so more than one can be in use at the same time.

`NULL_SIGNATURE` and the digest `NONE` protect nothing. They are for tests.

## BLS12-381

BLS signatures of different members can be added up to one, and for one key and message there is exactly one signature that
verifies. Ethereal needs the second: a member cannot choose its value for a vote
([ADR-0021](adr/0021-ethereal-vote-with-member-values.md)). A join therefore brings a proof that the member has the secret of
its key.

It rests on pairings, on younger mathematics than Ed25519, and is not a NIST standard. Who breaks BLS could predict and
choose the values in the votes, and forge witness receipts. The units, votes and blocks are signed with the other
algorithm.

## Keys

An identifier can rotate its keys, and each event commits to the next ones in advance. A rotated key cannot extend the log
([ADR-0018](adr/0018-key-history-rules.md)). Nothing rotates keys by itself. Members of a committee have another key for
each view.

`FileKeyStore` and `JksKeyStore` keep private keys in a Java `KeyStore` with a password. The keys for the views are in the
`.consensus` directory beside the block store, and are not encrypted. There is no support for hardware security modules.

## Quantum computers

None of the signatures or key agreements would resist a large one. There is no plan with dates for others.
