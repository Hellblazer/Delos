# Multi-Tenant Demo

One `SqlStateMachine` for several tenants, with a schema for each. It is a sketch of the data layout: it forms no group, and
`putDocument` builds the transaction without submitting it. [simple-kv-store](../simple-kv-store/README.md) shows a
transaction that goes through CHOAM.

It has nothing to do with the subdomains of the `model` module, or with GraalVM isolates.

## Tenants

`MultiTenantDemo` keeps a `TenantContext` for each tenant, and makes the names of the tables with it:

```java
var properties = new Properties();
properties.setProperty("user", "sa");
var demo = new MultiTenantDemo("jdbc:h2:mem:app", properties, checkpointDir);

demo.registerTenant("tenant-1", "t1", "ACME Corporation");
demo.registerTenant("tenant-2", "t2", "Widget Inc");

demo.getTenant("tenant-1").getTableName("documents");  // "t1.documents"
```

The schemas come from `multi-tenant-changelog.xml`, which `getGenesisData()` puts in the genesis block. A tenant that is
added later needs a migration.

## Reads and Writes

```java
demo.putDocument("tenant-1", "budget", "Budget", "...");  // builds a transaction for t1.documents
demo.getDocument("tenant-1", "budget");                   // reads t1.documents
demo.listDocuments("tenant-1");
```

With CHOAM behind it, all tenants would share one order of transactions, and their load. Reads go to the database of the
member that is asked, which can be behind the others.

## What separates the tenants

The application does, by choosing the schema. The database does not stop a query on another one: whoever may submit
transactions can write in all of them. An application would need a check such as [Delphinius](../../delphinius/README.md)
before it.

## Tests

```bash
./mvnw test -pl examples/multi-tenant-demo
```

They check the contexts, the names, unknown tenants and the genesis data. They do not check that documents are stored.
