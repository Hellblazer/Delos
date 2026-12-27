# Documentation

Delos is a hobby project. These pages describe what the code does today, as far as anybody has checked. Where a page and the
code differ, the code is right.

## Begin here

- [README](../README.md): what it is, and how to build it
- [Quick start for developers](DEVELOPER_QUICKSTART.md)
- [Architecture](ARCHITECTURE.md): how the modules fit together
- [API reference](API_REFERENCE.md): its examples are compiled as tests
- [Glossary](GLOSSARY.md)

## Running it

- [Running Delos](RUNNING.md): the demo node, and what to know for a node of your own
- [Changing the version](UPGRADE_PROCEDURES.md), and forming a new chain
- [Recovery](DISASTER_RECOVERY.md): lost members, lost files, stuck groups
- [When CHOAM stalls](choam/stall-recovery-operator-guide.md)
- [Validation of the state in CHOAM](choam/state-validation-operator-guide.md), and [for developers](choam/state-validation-developer-guide.md)
- [Byzantine detection](operations/byzantine-detection-operations.md), and [how to weigh its layers](operations/weight-tuning-methodology.md)
- [Known issues](known-issues.md)

## Security

- [Threat model](SECURITY_THREAT_MODEL.md)
- [Algorithms](CRYPTOGRAPHY_ALGORITHMS.md)
- [Threat model of Stereotomy](../stereotomy/docs/THREAT_MODEL.md)

## Working on it

- [Contributing](../CONTRIBUTING.md)
- [Build](BUILD.md) and [IDE setup](IDE_SETUP.md)
- [Testing](TESTING_GUIDE.md)
- [Code quality](CODE_QUALITY_STANDARDS.md)
- [Exceptions and faulty members](BYZANTINE_EXCEPTION_HANDLING.md)
- [Adding a layer to the detection](development/adding-byzantine-layers.md)
- [Template for the README of a module](MODULE_DOCUMENTATION_TEMPLATE.md)

## Why it is as it is

- [Architecture decision records](adr/)
- [Research and design reviews](rdr/README.md)
- [Formal models](../formal/README.md) in TLA+

`docs/plans`, `docs/metrics`, and the dated reports in the modules are records of the work at their time.

## Modules

The README of each module is linked from the [main README](../README.md#modules).
