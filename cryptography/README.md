# Cryptography

Digests, signatures and keys that name their own algorithm, and the Bloom filters that the gossip uses.

## Digests and signatures

A `Digest` and a `JohnHancock` (a signature) carry the code of their algorithm, so whoever reads one knows how to check
it.

| | Algorithms | Default |
|---|---|---|
| `DigestAlgorithm` | BLAKE2b, BLAKE2s, BLAKE3, SHA-2 and SHA-3, see the enum | `BLAKE2B_256` |
| `SignatureAlgorithm` | Ed25519, Ed448, BLS12-381, and `NULL_SIGNATURE` for tests | `ED_25519` |

There is no RSA or ECDSA signature. [CRYPTOGRAPHY_ALGORITHMS.md](../docs/CRYPTOGRAPHY_ALGORITHMS.md) has the details.

```java
Digest digest = DigestAlgorithm.DEFAULT.digest("hello world".getBytes());

KeyPair keyPair = SignatureAlgorithm.DEFAULT.generateKeyPair();
Signer signer = new Signer.SignerImpl(keyPair.getPrivate(), ULong.MIN);
JohnHancock signature = signer.sign("message".getBytes());

Verifier verifier = new Verifier.DefaultVerifier(keyPair.getPublic());
boolean valid = verifier.verify(signature, "message".getBytes());
```

More is in the [API reference](../docs/API_REFERENCE.md#cryptography-identifiers-and-signatures).

A `JohnHancock` can hold the signatures of several keys. `SigningThreshold` says how many of them, or which weights, are
enough.

## The rest

| Package or class | What it is |
|------------------|------------|
| `HexBloom` | The digests of a set XORed together, with a Bloom filter of its members. Fireflies identifies its views with it. From [HEX-BLOOM](https://eprint.iacr.org/2021/773.pdf) |
| `bloomFilters` | Bloom filters, and `BloomWindow` for the elements seen lately |
| `cryptography.bls`, `cryptography.batch` | BLS signatures, their aggregation and their verification in batches |
| `cryptography.cert`, `cryptography.ssl` | Certificates and the TLS side of MTLS |
| `QualifiedBase64` | The text form of digests, keys and signatures |
| `RsaAccumulator` | A cryptographic accumulator |

The primitives come from the JDK and Bouncy Castle. No one outside the project has audited the module.

## Tests

```bash
./mvnw test -pl cryptography
```
