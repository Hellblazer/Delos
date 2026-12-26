# TLA+ models

Small models of Delos protocols, checked with TLC. [RDR-005](../docs/rdr/RDR-005-tla-formalization.md) says why and in what order. A model that passes shows that the abstraction holds within its bounds. It does not show that the Java does the same.

## Check them

```bash
./mvnw -Ptla -pl formal verify
```

or, without Maven, from any directory:

```bash
java formal/CheckModels.java
```

Both need a JDK 25 and nothing else. The first run gets the checker, TLA+ tools 1.7.4, from its GitHub release into `~/.cache/delos/tla` and verifies its SHA-256. The build does not check the models without `-Ptla`. The output of each run is in `formal/target/tla`. On GitHub, the workflow `formal.yml` checks them after a push that changes `formal` or the build around it.

The version is fixed in [CheckModels.java](CheckModels.java). 1.7.4 is used since the files of the 1.8.0 release are still being replaced, so a checksum for them does not last.

## Add one

1. Put the specification and its configurations in a directory here, named for the subsystem.
2. List each configuration in [models.txt](models.txt) with the result expected: `holds`, or the name of the invariant or property that it violates. A configuration that is not listed fails the check.
3. Add at least one control, the same model without the rule under test, that is expected to fail. Without one, a model that passes may be passing because it does nothing. Give a control for a temporal property only that one `PROPERTY`, as TLC does not name the one violated.
4. Say in the README of the directory which Java each action stands for, at which revision, and what is assumed.

The repository is public. A model that shows a weakness which is not fixed yet stays out of it until it is. Keep it in `formal/private`, which Git ignores.

A directory with a `models.txt` of its own is left out of the normal check, and is checked by `java formal/CheckModels.java DIRECTORY`. Use this for private models, and for slow ones in `formal/slow`. A model moves there with its `.tla` file.

A specification that several models use goes into `formal/shared`. Every model finds it there by its name.
