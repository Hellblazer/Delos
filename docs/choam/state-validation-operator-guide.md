# Validating the State of CHOAM

CHOAM is driven by a state machine. With the flag `STATE_VALIDATION`, a member checks before each transition that its state
allows it, and afterwards that the transition did what it should. It is a tool to find faults in CHOAM, is off by
default, and nothing depends on it.

## Turning it on

```bash
java -Dfeature.state.validation=true ...
```

or, before the `CHOAM` is created:

```java
FeatureFlags.STATE_VALIDATION.setEnabled(true);
```

The flag is read once, when a `CHOAM` is constructed. Changing it later, for example through the MBean
`com.hellblazer.delos.choam:type=FeatureFlagManager`, has no effect on one that exists. A member that has it on logs
`State machine validation ENABLED on: <member>`.

## What happens with a violation

`-Dfeature.state.validation.mode` says. It is read for each violation. A value that is not one of these counts as `LOG_ONLY`.

| Mode | Effect |
|------|--------|
| `LOG_ONLY` | Logs a warning, and goes on. The default |
| `ENFORCE` | Logs a warning and throws `IllegalStateException`. After a failed postcondition the transition has happened already |
| `METRICS_ONLY` | Counts it and logs nothing |

The warning begins with `State machine validation violation:`, and has the type (`PRECONDITION` or `POSTCONDITION`), the
state, the transition and the values that were found.

The counts go to a registry of Micrometer that belongs to that `CHOAM` and is not exported, so they cannot be scraped. Look
at the log.

## What to make of one

It is a fault in CHOAM, in the table of transitions that it is checked against, or in the reading of the state: the
values are read one after another without a lock, so a change by another thread in between can look like a violation. It is
no evidence that another member misbehaves. A violation is not handed to the detection of faulty members either.

Report one that comes back, with the warning and the log before it.

What it costs has not been measured in a running group.

See [the page for developers](state-validation-developer-guide.md) for how it works, and
[when CHOAM stalls](stall-recovery-operator-guide.md) for a member that makes no progress.
