# Weighing the Layers of the Byzantine Detection

`ByzantineIntelligenceCoordinator` makes one score per member out of what the layers say about it. `IntelligenceConfig` has the
weights and thresholds. The defaults are guesses: no group with real traffic, and no real fault, has been used to
choose them.

## How the score comes about

- Each layer gives a member a score from 0 to 1, or says nothing about it.
- The score of a member is the weighted average over the layers that have said something. So the weights matter only
  if two layers or more speak: with one, its score counts in full, whatever its weight.
- After each evaluation every score is multiplied by `scoreDecayRate`, until a layer reports again and the average is taken
  anew. So a member that no layer has anything against any more is forgotten by and by. A **lower** rate forgets faster.
- From `warningThreshold` on the coordinator calls `handleWarning`, from `criticalThreshold` on `handleCritical`, with
  `responseCooldown` between two calls for a member.

| Setting | Default |
|---------|---------|
| Weights | FIREFLIES 0.4, ETHEREAL 0.3, THOTH 0.2, GORGONEION 0.1. A layer without one gets 1.0 |
| `warningThreshold` | 0.5 |
| `criticalThreshold` | 0.8 |
| `scoreDecayRate` | 0.95 |
| `responseCooldown` | 15 s |

These are the weights of `IntelligenceConfig.defaults()`. The builder starts without any, so all layers count the same until
`layerWeights` is called. No provider for ETHEREAL exists yet.

## Changing it

To notice more, lower the warning threshold. To be wrong less often, raise it, or lower the weight of a layer that is often
wrong. Raise the critical threshold if healthy members are shunned: `FirefliesResponseHandler` acts on it.

```java
IntelligenceConfig.builder()
    .layerWeights(Map.of(
        IntelligenceConfig.LAYER_FIREFLIES, 0.4,
        IntelligenceConfig.LAYER_ETHEREAL, 0.3,
        IntelligenceConfig.LAYER_THOTH, 0.2,
        IntelligenceConfig.LAYER_GORGONEION, 0.1))
    .warningThreshold(0.5)
    .criticalThreshold(0.8)
    .build();
```

## What the test shows

```bash
./mvnw test -pl memberships -Dtest=WeightTuningValidationTest
```

It uses thresholds of its own, 0.15 and 0.6. It gives members made-up scores, 0.2 for a delay, 0.3 for a crash and 0.9 for
equivocation, and checks that they cross the lower threshold, and that members without any score do not. It shows that the
arithmetic is right. It says nothing about how many faults are found, or healthy members accused, in a real group.

To learn that, record what the layers report in a group without faults, and in one with a fault that you know of, and
compare.

See [Byzantine detection](byzantine-detection-operations.md) and
[ADR-0007](../adr/0007-cross-layer-byzantine-detection.md).
