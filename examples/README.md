# Delos Examples

| Example | What it shows |
|---------|---------------|
| [local-demo](local-demo/README.md) | A group of nodes in Docker containers, and simulations that run for hours |
| [simple-kv-store](simple-kv-store/README.md) | A table on the replicated database, in a test with four members |
| [fsm-workflow](fsm-workflow/README.md) | A state machine made of a Java enum |
| [multi-tenant-demo](multi-tenant-demo/README.md) | A schema per tenant in one state machine |

```bash
# From the root of the project: build the examples and what they need
./mvnw install -am -DskipTests -pl examples/local-demo,examples/simple-kv-store,examples/fsm-workflow,examples/multi-tenant-demo
```
