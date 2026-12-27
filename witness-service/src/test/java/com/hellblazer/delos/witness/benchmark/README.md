# Timing of BLS Signatures

`BLSPerformanceBenchmarkTest` times signing, checking and aggregating with BLS12-381 and Ed25519, and the parts of the
witness service around them. `Ed25519BLSComparisonTest` compares the two.

```bash
./mvnw test -pl witness-service -Dtest=BLSPerformanceBenchmarkTest
./mvnw test -pl witness-service -Dtest=BLSPerformanceBenchmarkTest#blsVerifyLatency
```

`BLSPerformanceBenchmarkTest` has the tag `performance`, so CI leaves it out.

- The limits in the test were set for one kind of machine, and are looser on CI machines. They are not promises, and
  no part of Delos depends on them
- It is a loop with a clock in one JVM, without a network. It says what a signature costs there, and nothing about a group
- `formatDetectionOverhead`, `phaseValidationOverhead` and `combinedDispatchOverhead` time the way to the right algorithm, without
  any cryptography. `fullPathBLSOperation` and `fullPathEd25519Operation` include it
- Compare only runs on the same quiet machine with the same JDK, and several of them

Measurements of January 2026 are in
[PHASE_1C_PERFORMANCE_BASELINES.md](../../../../../../../../docs/PHASE_1C_PERFORMANCE_BASELINES.md).
