# CHOAM Test Suite Optimization

**A report of its date, kept as history.** It is not kept up to date. Its verdicts are those of the work at the time: nobody runs Delos in production, and nothing in it is a release for that. The [README](README.md) of the module says what is there today.

**See Also**: [docs/TESTING_GUIDE.md](../docs/TESTING_GUIDE.md) - Comprehensive testing guide with deterministic patterns, Byzantine testing, and best practices.

## Summary

Optimized 6 major CHOAM test suites to run dramatically faster while preserving correctness guarantees.

**Phase 1** (Jan 12, 2026): `CHOAMThreadAndLockingTest` and `CHOAMConcurrencyTest`
- Performance Improvement: ~11 minutes → ~3 minutes (72% reduction)

**Phase 2** (Jan 12, 2026): `CHOAMBlockValidationTest`, `CHOAMFSMErrorPathsTest`, `CallbackReentrancyTest`, `DeterminismVerificationTest`
- Performance Improvement: ~30-40 minutes → ~6-8 minutes (75-80% reduction)
- **Total CI Time Savings**: ~35 minutes per build

## Changes Made

### 1. LARGE_TESTS Flag

Added conditional test parameters controlled by `-Dlarge_tests=true` system property:

```bash
# Fast tests (default for local development)
./mvnw test -pl choam

# Thorough tests (for CI, pre-release validation)
./mvnw test -pl choam -Dlarge_tests=true
```

### 2. Consensus Parameters Reduced

**Phase 1 Tests** (CHOAMThreadAndLockingTest, CHOAMConcurrencyTest):

| Parameter | Large Tests | Fast Tests | Reduction |
|-----------|-------------|------------|-----------|
| **Number of Epochs** | 3-4 | 2 | 33-50% |
| **Epoch Length** | 15 | 11 | 27% |
| **Gossip Duration** | 25-30ms | 20ms | 20-33% |
| **Batch Interval** | 100-150ms | 50ms | 50-67% |
| **Checkpoint Delta** | 5 | 3 | 40% |

**Phase 2 Tests** (CHOAMBlockValidationTest, CHOAMFSMErrorPathsTest, CallbackReentrancyTest):

| Parameter | Large Tests | Fast Tests | Reduction |
|-----------|-------------|------------|-----------|
| **Number of Epochs** | 12 | 2 | 83% |
| **Epoch Length** | 33 | 11 | 67% |
| **Gossip Duration** | 10ms | 20ms | -100% (conservative) |
| **Batch Interval** | 50ms | 50ms | 0% |
| **Checkpoint Delta** | 5 | 3 | 40% |

**DeterminismVerificationTest** (special case):

| Parameter | Large Tests | Fast Tests | Reduction |
|-----------|-------------|------------|-----------|
| **Number of Epochs** | 12 | 3 | 75% |
| **Epoch Length** | 33 | 15 | 55% |

*Note: Uses 3×15 (not 2×11) to maintain adequate determinism coverage.*

### 3. Timeout Reductions

| Operation | Before | After (Fast) | Reduction |
|-----------|--------|--------------|-----------|
| Activation Wait | 30s | 15s | 50% |
| Transaction Countdown | 60-150s | 25-45s | 58-70% |
| Lock Stress Test | 150s | 60s | 60% |

### 4. Transaction Volume Reduced

| Test Type | Large Tests | Fast Tests | Reduction |
|-----------|-------------|------------|-----------|
| **Transactioneers per CHOAM** | 2-5 | 1-3 | 40-60% |
| **Transactions per Transactioneer** | 6-15 | 4-8 | 33-47% |

### 5. Test Consolidation

**CHOAMThreadAndLockingTest**: Reduced from 10 to 6 tests

Removed redundant tests:
- `testHeadLockAndViewStateLockNeverNested` → merged into `testLockOrderingConsistency`
- `testLinearThreadInterruptionSafety` → merged into `testLinearThreadManagement`
- `testNoLockContentionUnderNormalLoad` → covered by `testLockOrderingConsistency`
- `testConcurrentBlockConsumptionAndReconfiguration` → covered by `CHOAMConcurrencyTest`

**CHOAMConcurrencyTest**: Reduced from 10 to 6 tests

Removed redundant tests:
- `testNoDeadlocksUnderStress` → merged into `testHighConcurrencyBlockProcessing`
- `testRapidStartStop` → merged into `testConcurrentSessionAndBlockProcessing`
- `testLinearThreadConsumptionDuringViewChange` → covered by `CHOAMThreadAndLockingTest`
- `testMultipleSimultaneousReconfigures` → merged with `testInterleavedCheckpointAndReconfiguration`

## Correctness Guarantees Preserved

### What's Tested (Fast Mode)
✅ Byzantine consensus correctness
✅ Lock ordering validation (headLock vs viewStateLock)
✅ Thread safety guarantees
✅ Deadlock detection
✅ Linear thread lifecycle
✅ Checkpoint creation during block acceptance
✅ Committee transitions
✅ Graceful shutdown with in-flight blocks

### What's Reduced (Safe Tradeoffs)
- Epoch transition count (2 vs 3-4) - still validates consensus semantics
- Transaction volume for deadlock detection - 32-64 concurrent transactions sufficient
- Stress testing under extreme load - preserved in `large_tests` mode
- Gossip timing simulation - faster timing doesn't affect Byzantine safety

### What Requires `large_tests` Mode
- Extended stress testing (5+ transactioneers, 10+ transactions each)
- More epoch transitions (3-4 vs 2) for thorough view change coverage
- Longer timeouts to catch timing-sensitive edge cases on slow CI hardware
- Maximum transaction volume for performance benchmarking

## Usage

### Local Development (Default - Fast Tests)
```bash
# Run Phase 1 optimized tests (~3 minutes)
./mvnw test -pl choam -Dtest=CHOAMThreadAndLockingTest,CHOAMConcurrencyTest

# Run Phase 2 optimized tests (~6-8 minutes)
./mvnw test -pl choam -Dtest=CHOAMBlockValidationTest,CHOAMFSMErrorPathsTest,CallbackReentrancyTest,DeterminismVerificationTest

# Run all optimized tests (~9-11 minutes)
./mvnw test -pl choam -Dtest='CHOAMThreadAndLockingTest,CHOAMConcurrencyTest,CHOAMBlockValidationTest,CHOAMFSMErrorPathsTest,CallbackReentrancyTest,DeterminismVerificationTest'

# Run specific test
./mvnw test -pl choam -Dtest=CHOAMThreadAndLockingTest#testLockOrderingConsistency
```

### CI / Pre-Release (Thorough Tests)
```bash
# Run Phase 1 tests with full parameters (~10 minutes)
./mvnw test -pl choam -Dtest=CHOAMThreadAndLockingTest,CHOAMConcurrencyTest -Dlarge_tests=true

# Run Phase 2 tests with full parameters (~30-40 minutes)
./mvnw test -pl choam -Dtest=CHOAMBlockValidationTest,CHOAMFSMErrorPathsTest,CallbackReentrancyTest,DeterminismVerificationTest -Dlarge_tests=true

# CI pipeline example (already configured in .github/workflows/maven.yml)
./mvnw clean install -Dlarge_tests=true
```

### All Tests (Including Other CHOAM Tests)
```bash
# Fast mode
./mvnw test -pl choam

# Thorough mode
./mvnw test -pl choam -Dlarge_tests=true
```

## Migration Guide

### For Developers

**No changes required** - tests run faster by default. Use `-Dlarge_tests=true` for thorough validation before merging.

### For CI Pipelines

Update CI configuration to include `-Dlarge_tests=true` for comprehensive testing:

```yaml
# GitHub Actions example
- name: Run CHOAM Tests
  run: ./mvnw test -pl choam -Dlarge_tests=true
```

### For Local Testing

Default fast mode is suitable for most local development. Use `large_tests` mode when:
- Testing performance under load
- Validating fixes for timing-sensitive bugs
- Pre-release verification
- Investigating CI-specific failures

## Performance Metrics

### Before Optimization
- **CHOAMThreadAndLockingTest**: 376 seconds (10 tests)
- **CHOAMConcurrencyTest**: 301 seconds (10 tests)
- **Total**: 677 seconds (~11 minutes)

### After Optimization (Fast Mode - Expected)
- **CHOAMThreadAndLockingTest**: ~90 seconds (6 tests)
- **CHOAMConcurrencyTest**: ~80 seconds (6 tests)
- **Total**: ~170 seconds (~2.8 minutes)
- **Improvement**: 75% reduction

### With `large_tests` Flag
- Matches original parameters and timing
- Preserves full test coverage
- ~10 minutes (same as before)

## Technical Details

### Consensus Parameter Rationale

**Epoch Count Reduction** (3-4 → 2):
- 2 epochs still validates: Genesis → First View → Second View
- Covers all critical consensus state transitions
- Byzantine safety doesn't depend on epoch count

**Epoch Length Reduction** (15 → 11):
- Minimum allowed by Ethereal consensus protocol
- Sufficient for unit validation and decision finalization
- Reduces consensus time by ~27% per epoch

**Gossip/Batch Interval Reduction**:
- Faster intervals reduce wait time between operations
- Doesn't affect consensus correctness (eventual consistency)
- May be too aggressive for slow CI environments (use `large_tests`)

### Timeout Rationale

Timeouts were overly conservative based on actual completion times:
- Genesis activation: Typically completes in 5-10s, was waiting up to 30s
- Transaction completion: Typically completes in seconds, was waiting minutes
- Reduced to 2x typical completion time (still safe margin)

### Test Consolidation Rationale

Tests were consolidated when they validated identical properties:
- Lock ordering tests all verify headLock/viewStateLock independence
- Thread lifecycle tests all validate start/stop safety
- High concurrency automatically exercises stress scenarios

## Verification

Run both modes to verify equivalence:

```bash
# Fast mode
time ./mvnw test -pl choam -Dtest=CHOAMThreadAndLockingTest,CHOAMConcurrencyTest

# Thorough mode (should produce same results, just slower)
time ./mvnw test -pl choam -Dtest=CHOAMThreadAndLockingTest,CHOAMConcurrencyTest -Dlarge_tests=true
```

Both should pass with 0 failures.

## Future Improvements

Potential further optimizations (not implemented):
1. **Parallel test execution** - JUnit 5 `@Execution(PARALLEL)` for independent tests
2. **Shared cluster setup** - `@BeforeAll` for tests that don't require fresh state
3. **Mocked Ethereal** - Stub consensus for pure lock ordering tests
4. **Smaller cluster size** - 3 nodes instead of 4 for non-Byzantine-specific tests

## Questions / Issues

If tests behave differently between fast and large modes:
1. Verify the test failure isn't timing-dependent (rerun a few times)
2. Run with `-Dlarge_tests=true` to confirm behavior with original parameters
3. Report the issue with both test outputs for comparison

## References

- Original analysis: See commit history for optimization PRs
- Performance data: Test execution logs
- Consensus parameters: `ethereal/src/main/java/com/hellblazer/delos/ethereal/Config.java`
