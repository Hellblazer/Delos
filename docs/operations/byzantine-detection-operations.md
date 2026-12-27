# Byzantine Detection Operations Guide

This guide covers configuration, monitoring, and operational procedures for the cross-layer Byzantine detection system.

## Overview

The Byzantine Intelligence Coordinator aggregates anomaly signals from multiple protocol layers to detect Byzantine behavior. It polls the layers, adds up their scores by weight, and calls a response handler above the thresholds.

It has been tried in tests only. The defaults are choices, not measurements.

## Configuration

### IntelligenceConfig Parameters

```java
IntelligenceConfig.builder()
    // Polling
    .defaultPollInterval(Duration.ofSeconds(5))
    .layerPollIntervals(Map.of(
        "ETHEREAL", Duration.ofSeconds(2),    // Consensus - time critical
        "FIREFLIES", Duration.ofSeconds(5),   // Membership - moderate
        "THOTH", Duration.ofSeconds(10),      // DHT - slower
        "GORGONEION", Duration.ofSeconds(10)  // Identity - infrequent
    ))

    // Thresholds
    .warningThreshold(0.5)
    .criticalThreshold(0.8)   // FirefliesResponseHandler shuns the member

    // Layer weights
    .layerWeights(Map.of(
        "FIREFLIES", 0.4,
        "ETHEREAL", 0.3,
        "THOTH", 0.2,
        "GORGONEION", 0.1
    ))

    // Anti-feedback
    .responseCooldown(Duration.ofSeconds(15))
    .maxResponsesPerInterval(10)
    .signalDeduplicationWindow(Duration.ofSeconds(30))

    // Score management
    .scoreDecayRate(0.95)  // 5% decay per evaluation cycle
    .build()
```

These are the defaults. A layer counts with its share of the weights, so a single layer reaches a threshold only if its own
score is high enough: see [weight tuning](weight-tuning-methodology.md).

## Monitoring

### Metrics

`MicrometerByzantineIntelligenceMetrics` records to a Micrometer registry, under `byzantine.intelligence.`:

| Metric | Type | Description |
|--------|------|-------------|
| `layer.poll.duration` | Timer | Time to poll each layer |
| `evaluation.cycle.duration` | Timer | Time of an evaluation |
| `aggregated.score` | Summary | The scores of the members |
| `tracked.members` | Summary | Members that have a profile |
| `detections.warning`, `detections.critical` | Counter | Members found above the thresholds |
| `responses.triggered`, `responses.failed` | Counter | Calls of the response handler |
| `responses.pending` | Gauge | Calls that have not finished |
| `responses.per.interval` | Summary | Responses in each interval |
| `cooldown.skips`, `rate.limited.skips` | Counter | Responses that were not triggered, and why |
| `signals.deduplicated` | Counter | Signals that were seen before |
| `provider.errors` | Counter | Providers that failed when polled |

## Operational Procedures

### Starting and Stopping

```java
var metrics = new MicrometerByzantineIntelligenceMetrics(registry);
var coordinator = ByzantineIntelligenceCoordinatorFactory.create(new FirefliesResponseHandler(view), metrics);
coordinator.registerProvider(new FireflyByzantineStateProvider(view));

coordinator.start();
// ...
coordinator.close();
```

`reset()` forgets all profiles and scores. The configuration cannot be changed while it runs: close it and make another.

## Troubleshooting

### High False Positive Rate

**Symptoms**: Many warning detections but no actual Byzantine behavior

**Causes**:
1. Warning threshold too low
2. Noisy layer contributing spurious signals
3. Network instability causing temporary anomalies

**Resolution**:
1. Raise `warningThreshold`
2. Reduce weight of noisy layer
3. Increase `scoreDecayRate` for faster signal aging

### Low Detection Rate

**Symptoms**: Known Byzantine nodes not being detected

**Causes**:
1. Thresholds too high
2. Layer weights misconfigured
3. Provider not returning anomaly state

**Resolution**:
1. Lower `warningThreshold` and/or `criticalThreshold`
2. Verify layer weights match signal quality
3. Check provider implementation

### Response Handler Failures

**Symptoms**: `responses.failed` counter increasing

**Causes**:
1. Fireflies view unavailable
2. Network partition
3. Handler timeout

**Resolution**:
1. Check Fireflies view health
2. Verify network connectivity
3. Increase handler timeout or implement retry logic

### Rate Limit Exhaustion

**Symptoms**: `rate.limited.skips` counter high during attacks

**Causes**:
1. `maxResponsesPerInterval` too low for attack intensity
2. Many simultaneous Byzantine members

**Resolution**:
1. Increase `maxResponsesPerInterval` temporarily
2. Consider batch response handling
3. Review if this is expected during attack

### Memory Growth

**Symptoms**: Increasing memory usage over time

**Causes**:
1. Member profiles not being cleaned up
2. Signal deduplication window accumulating entries

**Resolution**:
1. Ensure `reset()` called on view changes
2. Reduce `signalDeduplicationWindow` duration
3. Verify departed members are being cleaned up

## Related Documentation

- [Weight Tuning Methodology](weight-tuning-methodology.md)
- [ADR-007: Cross-Layer Byzantine Detection](../adr/0007-cross-layer-byzantine-detection.md)
- [Adding Byzantine Layers](../development/adding-byzantine-layers.md)
