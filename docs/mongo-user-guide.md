# MongoDB User Guide

This guide shows how to persist EMF models in MongoDB with Eclipse Fennec
Persistence. The MongoDB backend lives in the
`org.eclipse.fennec.persistence.mongo` bundle and follows the same design as
the JPA backend: you read and write EObjects through EMF's standard
`Resource` API — here over a `mongodb://` URI scheme.

The big difference to the JPA backend: **there is no ORM mapping step**.
EObjects are (de)serialized to BSON documents by the Fennec codec framework
(`org.eclipse.fennec.codec.bson`), directly from the Ecore metadata. No
`.eorm` file, no `EntityMapper`, no DDL generation — a registered `EPackage`
is all the mapping the backend needs.

## Contents

1. [Prerequisites](#prerequisites)
2. [Configuring the backend (OSGi)](#configuring-the-backend-osgi)
3. [Connection liveness](#connection-liveness)
4. [Server flavors: MongoDB, FerretDB, DocumentDB](#server-flavors-mongodb-ferretdb-documentdb)
5. [Plain-Java setup (non-OSGi)](#plain-java-setup-non-osgi)
6. [The `mongodb://` URI scheme](#the-mongodb-uri-scheme)
7. [CRUD through an EMF Resource](#crud-through-an-emf-resource)
8. [Queries](#queries)
9. [Identity: EMF ids and `_id`](#identity-emf-ids-and-_id)
10. [How the codec maps EObjects to BSON](#how-the-codec-maps-eobjects-to-bson)
11. [References and proxies](#references-and-proxies)
12. [Mixing JPA and MongoDB in one ResourceSet](#mixing-jpa-and-mongodb-in-one-resourceset)
13. [Error handling and diagnostics](#error-handling-and-diagnostics)
14. [What is not (yet) supported](#what-is-not-yet-supported)

## Prerequisites

- Java 21 or newer
- A reachable MongoDB server (the tests use a plain `mongo:7` container)
- An Ecore model whose persistent EClasses each have an identity — either one
  EID attribute (`iD="true"`) or a declared composite id (`idFeatures`, see
  [Composite identity](unified-persistence/composite-identity.md)); it becomes
  the document `_id`
- Bundles: `org.eclipse.fennec.persistence.mongo` plus its codec
  dependencies (`org.eclipse.fennec.codec`, `org.eclipse.fennec.codec.bson`),
  the metadata service (`org.eclipse.fennec.emf.osgi.metadata` plus
  `org.eclipse.fennec.emf.osgi.api`) and the MongoDB sync driver

If you are new to the framework as a whole, read
[Getting Started](getting-started.md) first — the EMF `Resource` usage
patterns are the same for both backends.

## Configuring the backend (OSGi)

Two factory PIDs configure the connection layer. Each configuration produces
one OSGi service.

### 1. The client — factory PID `persistence.mongo.client`

Creates a `com.mongodb.client.MongoClient` service. The service carries the
property `mongo.client.ident=<ident>` so database configurations can select
it.

```properties
# filename: persistence.mongo.client~main.cfg
ident=main
connectionString=mongodb://localhost:27017
```

| Key | Required | Purpose |
|-----|----------|---------|
| `ident` | yes | Unique client identifier; becomes the service property `mongo.client.ident` and the liveness condition id `fennec.liveness.<ident>` |
| `connectionString` | yes | Standard MongoDB connection string, e.g. `mongodb://user:pass@host:27017` |
| `flavor` | no | Server behind the wire protocol: `mongo` (default), `ferretdb`, `documentdb-pg`; see [Server flavors](#server-flavors-mongodb-ferretdb-documentdb) |
| `liveness.*` | no | Probe tuning, see [Connection liveness](#connection-liveness) |

### 2. The database — factory PID `persistence.mongo.database`

Resolves a named database from a bound client and registers it as a
`com.mongodb.client.MongoDatabase` service with the property
`mongo.database.alias=<alias>`.

```properties
# filename: persistence.mongo.database~library.cfg
alias=library
database=library
client.target=(mongo.client.ident=main)
```

| Key | Required | Purpose |
|-----|----------|---------|
| `alias` | yes | Logical name; becomes the service property `mongo.database.alias` |
| `database` | yes | Name of the MongoDB database |
| `client.target` | no | OSGi filter selecting the `MongoClient` service (recommended when more than one client exists) |
| `collections` | no | Types stored in a collection not named after them, as `<EClassName>=<collection>` entries; see below |

#### Collections not named after their type

Every type is stored in the collection of its name — `BikeParking` in `BikeParking`. Data
written outside this backend rarely follows that, so the database can name the collection
per type:

```json
"persistence.mongo.database~parking": {
  "alias": "parking",
  "database": "city",
  "collections": ["BikeParking=bikeparking", "Station=stations"]
}
```

`collections` is a `String[]`; the example uses the OSGi Configurator format, which can
express one. A plain `.cfg` holds strings only — a single entry works there
(`collections=BikeParking=bikeparking`), several do not.

The mapping changes only which collection is opened. URIs keep the type name
(`mongodb://parking/BikeParking#b1`), and so do the references stored in documents
(`/BikeParking#b1`) — so a reference stays valid if the mapping changes, and reads, keyed
reads, queries, `count`/`exist`, saves and the reference checks of a delete all reach the
mapped collection. The repository facade needs nothing of its own.

A malformed entry, a type mapped twice, two types mapped onto one collection, or a mapping
naming one of the backend's own collections (`_fennec_ownership`, `fennec.queries`) fails
the configuration: the database service does not register. The mapping is per database, so
two repositories on one database share it.

A read of a collection that does not exist answers empty, which looks like an empty
collection. The resource therefore reports it once per runtime: as a warning when the
collection was mapped (a configuration error), at INFO otherwise (it may simply not have
been written yet), naming the `collections` key as the remedy.

### 3. Resources through the `mongodb://` whiteboard

The bundle auto-mounts its resource factory: `MongoResourceFactoryComponent`
registers the single `Resource.Factory` for the `mongodb` protocol, and
emf.osgi wires it into every `ResourceSet` service. The component
whiteboard-tracks all `MongoDatabase` services and dispatches by URI
authority — `mongodb://<alias>/<collection>` addresses the database whose
`mongo.database.alias` property matches `<alias>`. No hand-wiring is needed:

```java
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

@Component
public class LibraryMongoService {

    @Activate
    public LibraryMongoService(@Reference ResourceSet resourceSet) {
        Resource people = resourceSet
                .createResource(URI.createURI("mongodb://library/Person"));
    }
}
```

Dispatch details:

- Databases are resolved **lazily** — a configured database that no URI ever
  addresses is never touched.
- A URI addressing an **unknown alias** still yields a resource; it fails
  with a clear diagnostic naming the alias on load/save instead of returning
  `null` (no silent fallback to another database).
- A `QueryProcessor` service with `persistence.query.backend=mongo` and a
  `CodecValueRegistry` service are picked up greedily and handed to every
  created resource.

If you want to pin one fixed database instead — or bring your own
`ResourceSet` — the exported `MongoResourceFactory` does the same wiring by
hand:

```java
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.resource.impl.ResourceSetImpl;
import org.eclipse.fennec.emf.osgi.metadata.MetadataService;
import org.eclipse.fennec.persistence.mongo.MongoResourceFactory;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

import com.mongodb.client.MongoDatabase;

@Component
public class LibraryMongoService {

    private final ResourceSet resourceSet = new ResourceSetImpl();

    @Activate
    public LibraryMongoService(
            @Reference(target = "(mongo.database.alias=library)") MongoDatabase database,
            @Reference MetadataService metadataService) {
        resourceSet.getPackageRegistry()
                .put(LibraryPackage.eNS_URI, LibraryPackage.eINSTANCE);
        resourceSet.getResourceFactoryRegistry().getProtocolToFactoryMap()
                .put("mongodb", new MongoResourceFactory(database, metadataService, null));
    }
}
```

The third `MongoResourceFactory` argument is an optional
`CodecValueRegistry` for custom value (de)serialization — pass `null` to use
the codec defaults. The `MetadataService` must know every `EPackage` you
persist; in OSGi it tracks `EPackage` services automatically, so a model
bundle that publishes its `EPackageConfigurator` (the generated one does)
needs no explicit registration.

When a component `@Reference`s the `MongoDatabase` service directly, standard
DS lifecycle applies: your component only activates while a verified
connection exists, and deactivates when it goes away — see the next section.

## Connection liveness

Creating a MongoDB client performs no I/O — the driver connects lazily in
the background. The backend therefore does **not** register the
`MongoClient` service just because a configuration exists. Instead the
service is registered through a liveness gate: it appears only after a
`ping` probe verifies the connection, and it disappears again (together with
all dependent `MongoDatabase` services) when the connection breaks. Presence
of the service means *the connection works* — see
Connection Liveness for the full concept.

Consequences for you as a user:

- **Startup order does not matter.** If MongoDB comes up after the OSGi
  framework, the services appear as soon as the first probe succeeds
  (retries run with exponential backoff).
- **Recovery is automatic.** A driver topology listener triggers immediate
  probes on reachability changes, so both failure detection and recovery are
  faster than the polling interval.
- While the gate is UP it additionally registers an
  `org.osgi.service.condition.Condition` with
  `osgi.condition.id=fennec.liveness.<ident>` — useful to gate whole
  subsystems on database availability.

The probe is tuned with `liveness.*` keys on the client configuration:

```properties
# filename: persistence.mongo.client~main.cfg
ident=main
connectionString=mongodb://localhost:27017
liveness.checkInterval=10
liveness.failureThreshold=3
```

See the [Configuration Reference](configuration-reference.md#connection-liveness)
for the full key table and defaults (`liveness.enabled`,
`liveness.checkInterval`, `liveness.checkTimeout`,
`liveness.failureThreshold`, `liveness.retryMin`/`liveness.retryMax`).

## Server flavors: MongoDB, FerretDB, DocumentDB

The MongoDB wire protocol is no longer served only by MongoDB. **FerretDB 2.x** speaks it on
top of PostgreSQL with the **DocumentDB extension** (`pg_documentdb_core` /
`pg_documentdb_api` — originally Microsoft, now under the Linux Foundation), which stores
documents in a native Postgres `bson` type; Microsoft ships its own gateway in front of the
same engine.

This backend reaches all of them through the same Mongo Java driver, so nothing changes for
your model or your code:

- the URI scheme stays `mongodb://<alias>/<collection>`
- the query backend id stays `mongo`
- the same `MongoResourceFactory` and the same translation are used

What differs is the **query capability set** the server can serve. The `flavor` declares which
server is at the other end, so an unsupported construct is refused up front with a
`Diagnostic` instead of failing inside the driver.

> A native PostgreSQL backend — JDBC, `jsonb`/`bson` columns, TimescaleDB hypertables — is
> *not* a flavor. Different driver, different configuration, different resource
> implementation; that belongs in a backend of its own (see issue #96 for the time-series
> store).

### Configuring the flavor

`flavor` belongs to the **client** configuration, because it describes the server. It is
propagated from there to the database services and on to the resources, so there is exactly one
place to set it:

```properties
# filename: persistence.mongo.client~ferret.cfg
ident=ferret
connectionString=mongodb://postgres:secret@localhost:27017/
flavor=ferretdb
```

| Value | Server |
|-------|--------|
| `mongo` (default) | MongoDB itself |
| `ferretdb` | FerretDB 2.x over PostgreSQL + DocumentDB extension |
| `documentdb-pg` | Microsoft/Linux-Foundation DocumentDB gateway over the same extension |

There is deliberately no `postgres` flavor: the capability boundary is drawn by the DocumentDB
extension, not by PostgreSQL, and `ferretdb` and `documentdb-pg` are two gateways in front of
that same engine. There is no bare `documentdb` either — Amazon DocumentDB is an unrelated
product with different gaps, and the short name would invite confusing the two.

An unknown value fails the client configuration instead of silently falling back, since a wrong
flavor means a capability declaration that does not describe the server.

On the first successful liveness probe the client verifies the configured flavor against the
server's `buildInfo` and logs a warning on mismatch. Detection cannot *replace* the
configuration — the capability set has to be known before any connection exists, because
`validate()` may be called first — and note that FerretDB reports a MongoDB version
(`version: 7.0.77` when this was measured); only a nested `ferretdb` document identifies it, so
a version check alone would conclude "real MongoDB".

### Capability matrix

| Capability | `mongo` | `ferretdb` | `documentdb-pg` |
|------------|---------|------------|-----------------|
| Query features (`where`, `sort`, projection, aggregation, pipelines, geo, type/temporal/string functions) | all | all | all |
| Multi-document transactions (`StoreFeature.TRANSACTION_BRACKET`) | replica set / mongos only | no | yes |
| Delete ignoring references (`StoreFeature.DELETE_IGNORE_REFERENCES`) | yes | yes | yes |
| Delete clearing references (`StoreFeature.DELETE_CLEAR_REFERENCES`) | yes | yes | yes |
| Reports itself in `buildInfo` as | MongoDB (`gitVersion`) | `ferretdb` sub-document | nothing |

<!-- flavor-gaps:ferretdb -->
No measured query-feature gaps.
<!-- /flavor-gaps -->

<!-- flavor-gaps:documentdb-pg -->
No measured query-feature gaps.
<!-- /flavor-gaps -->

Both gateway rows are **measurements**, not estimates: the full persistence TCK was run against
`ghcr.io/ferretdb/ferretdb-eval:2` (FerretDB 2.7.0) and against
`ghcr.io/microsoft/documentdb/documentdb-local` (PostgreSQL 17 + DocumentDB extension +
`documentdb_gateway`), and both passed in their entirety — including the constructs one would
expect to be missing: 2dsphere geo predicates, `$convert`/`$type`, `$filter` + `$size`
collection counts, temporal and extended string functions, and count-distinct aggregation. Scope
of that claim is "no gap in what the TCK exercises"; a feature the suite does not reach is
untested rather than proven.

Query-wise the two gateways are identical, which is unsurprising — the same Postgres extension
does the query work. **They are not interchangeable, though**, and the difference is
transactions: the DocumentDB gateway announces itself as mongos (`hello.msg=isdbgrid`) and
genuinely serves client-session transactions, while FerretDB presents a standalone server and
cannot. That needs no flavor declaration — the resource probes the deployment at runtime, so
FerretDB simply does not declare `TRANSACTION_BRACKET` and `begin()` refuses with a `Diagnostic`
naming the feature, while on DocumentDB brackets commit for real.

The table above is verified against the code by `MongoFlavorDocumentationTest`, so it cannot
quietly rot.

### Complete setups per flavor

Each block below is self-contained: container, both configurations, and the resource URI. Two
configurations are always needed — the client (server and flavor) and the database (the alias the
URI addresses). A client alone registers no resource factory, and `mongodb://…` would fail with
*"No MongoDB database with alias … is available"*.

Every `docker` command works unchanged with `podman`.

#### MongoDB

A single-node replica set — that is what unlocks multi-document transactions; a plain standalone
works for everything except `CommandResource.begin()`.

```bash
docker run -d --name mongo -p 27017:27017 mongo:7 --replSet rs0
docker exec mongo mongosh --quiet --eval 'rs.initiate()'
```

```properties
# filename: persistence.mongo.client~main.cfg
ident=main
connectionString=mongodb://localhost:27017/?directConnection=true
# flavor=mongo is the default and may be omitted
```

```properties
# filename: persistence.mongo.database~library.cfg
alias=library
database=library
client.target=(mongo.client.ident=main)
```

Resources: `mongodb://library/<collection>`

#### FerretDB 2.x

The evaluation image bundles PostgreSQL, the DocumentDB extension and the gateway in one
container:

```bash
docker run -d --name ferretdb -p 27017:27017 \
  -e POSTGRES_PASSWORD=secret \
  ghcr.io/ferretdb/ferretdb-eval:2
```

```properties
# filename: persistence.mongo.client~ferret.cfg
ident=ferret
connectionString=mongodb://postgres:secret@localhost:27017/
flavor=ferretdb
```

```properties
# filename: persistence.mongo.database~ferretlibrary.cfg
alias=ferretlibrary
database=library
client.target=(mongo.client.ident=ferret)
```

Resources: `mongodb://ferretlibrary/<collection>`

What to know:

- **`POSTGRES_PASSWORD` is mandatory** — without it the container exits immediately.
- **Credentials belong in the connection string**; the gateway authenticates against the
  PostgreSQL role (`postgres` in the eval image).
- It takes noticeably longer to start than MongoDB: PostgreSQL comes up and the extension is
  installed before the wire port opens. The liveness gate handles that on its own — the service
  simply appears later.
- **No transactions.** FerretDB presents a standalone server, so `TRANSACTION_BRACKET` stays
  undeclared and `begin()` refuses with a `Diagnostic`.

For a split setup — separate PostgreSQL and gateway, which is what you want beyond evaluation:

```yaml
# filename: docker-compose.yml
services:
  postgres:
    image: ghcr.io/ferretdb/postgres-documentdb:17
    environment:
      POSTGRES_USER: postgres
      POSTGRES_PASSWORD: secret
      POSTGRES_DB: postgres
    volumes:
      - pgdata:/var/lib/postgresql/data
  ferretdb:
    image: ghcr.io/ferretdb/ferretdb:2
    depends_on:
      - postgres
    environment:
      FERRETDB_POSTGRESQL_URL: postgres://postgres:secret@postgres:5432/postgres
    ports:
      - "27017:27017"
volumes:
  pgdata:
```

The client configuration is identical — only the credentials follow whatever the PostgreSQL role
uses.

#### DocumentDB gateway

The Microsoft/Linux-Foundation emulator: PostgreSQL, the extension and `documentdb_gateway` in one
container.

```bash
docker run -d --name documentdb -p 10260:10260 \
  -e ALLOW_EXTERNAL_CONNECTIONS=true \
  -e ENFORCE_SSL=false \
  ghcr.io/microsoft/documentdb/documentdb-local:latest
```

```properties
# filename: persistence.mongo.client~docdb.cfg
ident=docdb
connectionString=mongodb://default_user:Admin100@localhost:10260/?directConnection=true
flavor=documentdb-pg
```

```properties
# filename: persistence.mongo.database~docdblibrary.cfg
alias=docdblibrary
database=library
client.target=(mongo.client.ident=docdb)
```

Resources: `mongodb://docdblibrary/<collection>`

Four things differ from MongoDB, and each one costs an afternoon if you hit it blind:

- **The port is 10260**, not 27017 (`DOCUMENTDB_PORT`).
- **`ALLOW_EXTERNAL_CONNECTIONS` defaults to `false`.** Without it the gateway binds
  container-locally and the published port refuses every connection.
- **Credentials are required**; the image creates the role `default_user` / `Admin100` on first
  start (`USERNAME` / `PASSWORD`).
- **TLS.** The image defaults to `ENFORCE_SSL=true` with a self-signed certificate. `mongosh`
  waves that through with `tlsAllowInvalidCertificates=true`, but **that is not a MongoDB Java
  driver option** — the driver ignores the unknown parameter, PKIX validation then fails with
  `SSLHandshakeException: unable to find valid certification path`, and because every operation
  burns a full `serverSelectionTimeout` the symptom is a *hang*, not an error. `tlsInsecure`
  does not disable chain validation for the Java driver either.

  `ENFORCE_SSL=false` above is the honest simplification for a local example. For anything real,
  keep TLS on and make the JVM trust the certificate — mount your own via `CERT_PATH` /
  `KEY_FILE`, or import the gateway's into a truststore:

  ```bash
  docker cp documentdb:/home/documentdb/gateway/certs/documentdb.pem ./documentdb.pem
  keytool -importcert -alias documentdb -file documentdb.pem \
    -keystore documentdb.jks -storepass changeit -noprompt
  # then run the JVM with:
  #   -Djavax.net.ssl.trustStore=documentdb.jks -Djavax.net.ssl.trustStorePassword=changeit
  ```

  and connect with `?tls=true` (no `tlsInsecure`).

Unlike FerretDB it **does** serve transactions: it announces itself as mongos, and command
brackets commit for real.

### Verifying a setup

You do not have to run a query to find out whether it worked — the services answer that by
existing. Both backends follow *"presence indicates functionality"* (see
[Connection liveness](#connection-liveness)): creating a Mongo client performs no I/O, so the
`MongoClient` service is registered only after a `ping` succeeds, and it disappears again when the
connection breaks. So:

- **`MongoClient` service present** (property `mongo.client.ident=<ident>`) → the server is
  reachable and authenticated.
- **`MongoDatabase` service present** (property `mongo.database.alias=<alias>`) → the alias your
  URI addresses exists. It carries `mongo.flavor` too, propagated from the client — that is the
  value the resource factory uses, so reading it tells you which capability set your resources
  actually got.
- **Condition `osgi.condition.id=fennec.liveness.<ident>`** present → the same signal for
  `@Reference` targets, so your own components can wait for it.

In the Gogo shell:

```
services (mongo.client.ident=ferret)
services (mongo.database.alias=ferretlibrary)
```

**Distinguishing the two failure classes** matters when nothing shows up, and the liveness runtime
is what separates them:

| Symptom | Meaning |
|---|---|
| No service, but a gate exists reporting `DOWN` with a failure message | The configuration was accepted; the **server** is unreachable, wrong credentials, wrong port |
| No service and **no gate** | The **configuration** was rejected — e.g. an unknown `flavor` value. The component never activated, so nothing ever probed |

Both are covered by OSGi integration tests (`MongoLivenessTest`,
`MongoFlavorConfigurationTest`), including the negative case: a client configured with
`flavor=postgres` registers no service *and* produces no gate.

If the flavor does not match the server, the client logs a warning on its first successful probe
(JUL, logger `org.eclipse.fennec.persistence.mongo.config.MongoClientComponent`, level `WARNING`)
naming both the configured and the detected side. It is a warning rather than a correction: the
capability set must not change underneath a running resource.

### Running the test suite against a flavor

```bash
./gradlew :org.eclipse.fennec.persistence.tck:test -Dmongo.test.flavor=ferretdb
./gradlew :org.eclipse.fennec.persistence.tck:test -Dmongo.test.flavor=documentdb-pg
```

When checking such a run, look at the number of *executed* tests, not at the build result: the
suite skips itself via JUnit assumptions when no server is reachable, so an unreachable container
produces a green build that measured nothing.

## Plain-Java setup (non-OSGi)

Outside OSGi you create the driver objects and the metadata service
yourself. This is exactly what the compatibility test suite
(`MongoPersistenceTckTest`) does:

```java
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.resource.impl.ResourceSetImpl;
import org.eclipse.fennec.emf.osgi.metadata.MetadataServices;
import org.eclipse.fennec.emf.osgi.metadata.MetadataWhiteboard;
import org.eclipse.fennec.persistence.mongo.MongoResourceFactory;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;

MongoClient client = MongoClients.create("mongodb://localhost:27017");
MongoDatabase database = client.getDatabase("library");

MetadataWhiteboard metadataService = MetadataServices.createWhiteboard();
metadataService.registerPackage(libraryPackage);

ResourceSet resourceSet = new ResourceSetImpl();
resourceSet.getPackageRegistry().put(libraryPackage.getNsURI(), libraryPackage);
resourceSet.getResourceFactoryRegistry().getProtocolToFactoryMap()
        .put("mongodb", new MongoResourceFactory(database, metadataService, null));
```

`MetadataServices.createWhiteboard()` needs the metadata implementation on
the classpath — in this workspace that comes with
`org.eclipse.fennec.emf.osgi.component.minimal` on the testpath. Note also
that no liveness gate exists in this mode — you own the client lifecycle,
including error handling for an unreachable server.

## The `mongodb://` URI scheme

```
mongodb://<db>/<collection>[/<id>]
```

- `<db>` — the URI authority. It is **addressing only**: the actual
  connection is the `MongoDatabase` injected into the factory. Use a stable
  name (the database alias is a good choice) and keep it consistent within a
  ResourceSet — reference URIs written into documents are built from it.
- `<collection>` — the type name, which is also the collection unless the
  database maps the type to another one (`collections`, see
  [the database configuration](#2-the-database--factory-pid-persistencemongodatabase)).
  The backend resolves the EClass for decoding by looking the segment up as
  a classifier in the ResourceSet's package registry (falling back to the
  global registry). `Options.OPTION_TABLE_NAME` with an EClass value in the
  load/save options overrides both the segment and the type hint.
- `<id>` — optional. With an id segment, `load` fetches exactly the one
  document with that `_id`; without it, the whole collection is loaded.

Examples: `mongodb://library/Book` (all books),
`mongodb://library/Book/42` (one book).

## CRUD through an EMF Resource

The examples below mirror the verified TCK tests
(`AbstractPersistenceTCK` in `org.eclipse.fennec.persistence.tck`).

### Create / update (upsert)

```java
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.resource.Resource;

Resource resource = resourceSet.createResource(URI.createURI("mongodb://library/Book"));
resource.getContents().add(book);
resource.save(null);
```

`save` performs a **bulk upsert**: every root object in `getContents()` is
encoded to a BSON document and written with a replace-by-`_id` (upsert)
model in one `bulkWrite`. New documents are inserted, existing ones
replaced.

### Read

```java
Resource books = resourceSet.createResource(URI.createURI("mongodb://library/Book"));
books.load(null);
for (EObject book : books.getContents()) {
    // ...
}
```

For large collections, load in pages:

```java
import org.eclipse.fennec.persistence.Options;

Map<Object, Object> options = new HashMap<>();
options.put(Options.OPTION_PAGE_SIZE, 1000);
books.load(options);
```

### Delete, count, exist

Mongo resources implement `PersistenceResource` (like the JPA backend):

```java
import org.eclipse.fennec.persistence.resource.PersistenceResource;

PersistenceResource persistence = (PersistenceResource) resource;
persistence.exist();      // true if the collection has any document
persistence.count();      // number of documents in the collection
persistence.delete(null); // deletes each object currently in contents by _id
```

Note: `count()` and `exist()` operate on the **whole collection** — they
ignore an id segment in the URI. `delete` removes exactly the documents
whose ids match the resource contents, then clears the contents.

What `delete` does about references to the deleted objects
([contract §4c](unified-persistence/conformance-and-capabilities.md)):

- A reference from a **single-valued** end, or any **unidirectional** reference, refuses the
  delete with `CODE_REFERENTIAL_INTEGRITY` — nothing is removed.
- A reference held in the **many-valued end of a bidirectional** reference (an n:m link, a
  customer's list of orders) is pulled from the referring documents, then the objects go.
- `Options.OPTION_DELETE_IGNORE_REFERENCES` skips all of it: no lookup, and references may be
  left dangling. `Options.OPTION_DELETE_CLEAR_REFERENCES` pulls or unsets every reference first;
  only a required single-valued reference (`lowerBound >= 1`) still refuses.

```java
persistence.delete(Map.of(Options.OPTION_DELETE_CLEAR_REFERENCES, true));
```

The lookups run on `<field>._ref` of the referring collections, which the delete path indexes on
first use (#345). They cover every package the resource knows — the metadata service's packages
and the resource set's registry, the global registry only as the last resort (#354) — so a class
in another package that references or extends the deleted type is found too.

### Streaming

Mongo resources implement `StreamingResource`; documents are decoded one by
one from a server cursor instead of materialising the whole collection:

```java
import java.util.stream.Stream;
import org.eclipse.fennec.persistence.resource.StreamingResource;

Resource resource = resourceSet.createResource(URI.createURI("mongodb://library/Book"));
try (Stream<EObject> stream = ((StreamingResource) resource).stream()) {
    stream.forEach(book -> process(book));
}
```

`Options.OPTION_PAGE_SIZE` sets the cursor batch size. An OSGi
`PushStream` view is available through the shared helper:

```java
import org.eclipse.fennec.persistence.pushstreams.PersistencePushStreams;
import org.osgi.util.pushstream.PushStream;

try (PushStream<EObject> stream = PersistencePushStreams.createPushStream(
        (StreamingResource) resource, null, null, null)) {
    stream.forEach(book -> process(book));
}
```

## Queries

Mongo resources implement `QueryableResource` and run the same canonical
queries as the JPA backend. The `QueryProcessor` with
`persistence.query.backend=mongo` (`MongoQueryProcessor`) translates a query
into a filter or an aggregation pipeline and is handed to every resource of
the whiteboard (see [Resources through the `mongodb://`
whiteboard](#3-resources-through-the-mongodb-whiteboard)).

```java
import org.eclipse.fennec.persistence.query.api.QueryResult;
import org.eclipse.fennec.persistence.query.api.QueryableResource;

Resource resource = resourceSet.createResource(URI.createURI("mongodb://library/Book"));
try (QueryResult result = ((QueryableResource) resource).query(query)) {
    result.objects().forEach(book -> process(book));
}
```

The normal route is the repository facade (factory PID
`fennec.repository.mongo`), whose `prepare` validates a query against this
processor before it is ever executed — see the
[Repository User Guide](repository-user-guide.md). How to build queries,
and which features exist, is the [Query User Guide](query-user-guide.md).

What a flavor serves is in the [capability matrix](#capability-matrix). A
query that uses a feature the flavor does not declare is refused with a
`Diagnostic` instead of being filtered in memory.

## Identity: EMF ids and `_id`

The EMF ID attribute (`eClass().getEIDAttribute()`) maps to the MongoDB
`_id` field:

- `int`/`Integer` and `long`/`Long` ids are stored as native BSON int32 /
  int64; everything else is stored as a string.
- A **composite id** — declared with the `idFeatures` annotation, see
  [Composite identity](unified-persistence/composite-identity.md) — is stored
  as a structured `_id` sub-document with one field per id attribute, in
  declaration order (`{"_id": {"orderId": "o1", "lineNo": 2}}`). Its
  components are assigned by the application, never generated; an unset one
  fails the save. Keyed access uses the fragment form `#orderId=o1,lineNo=2`.
  This storage form is the backend's policy and overrides codec annotations
  in the model unless `OPTION_ID_CONFIG_FROM_MODEL` is set.
- An EClass with **neither** an EID attribute nor a composite id cannot be
  saved — `save` fails with an `IOException`.
- **Id generation** works for String-typed id attributes only: when the id
  is unset at save time, the backend generates a MongoDB `ObjectId` hex
  string and **writes it back** into the EObject. For numeric id attributes
  an unset id fails the save with a clear error (`cannot generate an
  ObjectId`) instead of inventing values — assign numeric ids yourself.

```java
EObject person = EcoreUtil.create(personClass);   // String-typed id, unset
person.eSet(personName, "Generated");
resource.getContents().add(person);
resource.save(null);
String id = EcoreUtil.getID(person);              // ObjectId hex, written back
```

## How the codec maps EObjects to BSON

Serialization is *BsonDocument-direct*: each root EObject is written into /
read from a `BsonDocument` through the Fennec codec's BSON format delegates
— no intermediate byte stream, no reflection-generated entity classes.

What this means for you:

- **No mapping artefact.** Unlike the JPA backend there is no
  `EntityMappings`/`.eorm` model, no processors, no DDL. The document shape
  follows the Ecore structure directly: attributes become fields,
  containment children become embedded sub-documents.
- **The `MetadataService` is the type source.** It supplies the codec with
  the registered `EPackage`s so documents can be decoded back into the right
  EClasses. Register every persisted package (in OSGi, bind the
  `MetadataService` from `org.eclipse.fennec.emf.osgi.metadata` — it picks up
  `EPackage` services by itself; in plain Java, call
  `MetadataWhiteboard.registerPackage`).
- **The model's persisted form is stored.** A `derived` or `volatile` feature that is
  not `transient` and is changeable is written and read like any other (issue #363) —
  the rule XMI follows, and the one the JPA backend applies too. The codec skips such
  features by default, so the resource forces them per feature on its resource plane.
  This is what keeps a GeoJSON geometry's coordinates: `org.geojson.model` stores them in
  the volatile `data` attribute next to the transient `coordinates` object view, and the
  document carries `data`.
- **Custom value handling** is possible via an optional
  `CodecValueRegistry` passed to the factory (each resource gets its own
  copy).

Because there is no eorm model, the eorm-driven tuning of the JPA backend
(fetch modes, batch hints, column overrides) does not apply here.

## Codec settings for MongoDB

The resource rides the codec defaults — they are the recommended MongoDB
configuration, and several query features depend on them. These are overridable
through the normal codec configuration chain (globally, per EPackage or per
EClass, e.g. via EAnnotations); this is what each document carries and why it
matters:

| Setting | Default | Stored as | Why it matters for MongoDB |
|---|---|---|---|
| `typeInclude` / `typeKey` / `typeStrategy` | `true` / `_type` / `URI` | `_type: "http://…#//Car"` in every document | Decode resolves the concrete EClass from it (the `EXPECTED_TYPE` hint is only the fallback), and the **type predicates** (`isOf`, `pathAs`) translate against it — with `typeInclude=false` or strategy `NONE` they are refused. Keep `URI`: values are unambiguous across packages, and existing data already carries them |
| `superTypeSerialize` | `false` | `_supertype: [uris…]` when enabled | Opt-in. When enabled, `isOf` becomes a direct `_type`/`_supertype` match instead of a concrete-subtype closure — robust against subtypes added after the query was written. Off by default to keep documents lean |
| `dateFormat` | unset | native `BsonDateTime` | Leave it unset: temporal attributes then store natively, which the temporal query operators (`year()`…`second()`) and date comparisons require. A configured format stores strings — readable, but not date-queryable |
| `serializeDefault` | pinned to `true` by the resource for every persisted single-valued attribute and every unsettable feature | `deleted: false`, `count: 0`, `tint: "RED"` — a value equal to the default is in the document | Not overridable. Such an attribute always has a value, and the query translation reads a missing field as null: without the field, `eq(false)` and `not(eq(true))` both miss the object (issue #446). For an unsettable feature a written value means set, a missing one unset (issue #404). Single references have no default but null; empty many-valued features follow `serializeEmpty`, and the `$size` translation tolerates missing arrays either way |
| `smartCompression` | `false` (resolver global) | `_supertype` entries as full URIs | Only affects `_supertype` (with `superTypeSerialize` on): when enabled, supertypes from the document's own package are written in short form. It has no effect on default or empty values |

Recommendation for large collections: create an **index on the type field**
(`_type`, plus `_supertype` where serialized) — type predicates filter on it
directly.

One setting is **not** overridable: the reference key. BSON reserves `$ref`, so
the resource pins `refKey` to `_ref` on the codec's resource plane, which
outranks EPackage-, EClass- and feature-level annotations. See
[The reference key `_ref`](#the-reference-key-_ref) below.

## References and proxies

The backend follows standard EMF cross-document semantics — the same
contract as the JPA backend and XMI:

- **Containment references** are embedded *by default*: children are stored
  inside the owner's document and materialised eagerly with it
  (single-document ownership).
- **Cross-document containment** is supported as the exception. Attach a
  containment child to a resource of its own and it is stored as a reference
  marker instead of being inlined; on load `eGet` gives you the resolved
  child, owned by the parent and resident in its own resource — the residency is
  a Mongo property, the JPA backend reports the parent's resource instead (see
  its [user guide](jpa-user-guide.md#cross-document-containment-and-its-one-limitation)).
  You never see a proxy — `eContents` and `EcoreUtil.getAllContents` resolve too.
  **Ownership is honoured**: deleting the root, or dropping the owning
  subtree and saving, deletes the child document too — transitively, so a
  child hanging off a removed intermediate node goes as well. One caveat
  remains: such a child is invisible to queries filtering over that path,
  because the query layer assumes containment is embedded and refuses the
  path. See [Cross-document ownership](#cross-document-ownership) for the
  timing guarantee and its one limit.
- **Non-containment references** are stored as reference values (ids or EMF
  URIs) and loaded as **EMF proxies**. The first `eGet` resolves the proxy
  through the ResourceSet: the target resource's `getEObject` runs a
  find-by-`_id`, decodes the document, and replaces the proxy. As with the
  JPA backend, resolution requires the resource to live in a `ResourceSet`.
- Cross-resource references must follow standard EMF rules at save time:
  the target object must already be in a resource of the same ResourceSet
  **and have its id**, otherwise no reference URI can be written. A target in no
  resource, or one whose own resource is not saved yet and so has no id, refuses
  the save with an error diagnostic before anything is written (#342, #349) —
  the counterpart of XMI's dangling href. Save the target's resource first, or
  save through the repository, which assigns every id up front.
- **Bidirectional references store both ends**, each in its own object's
  document, as XMI does. EMF keeps the ends consistent in memory; when both ends
  change and live in different resources, save both resources
  ([contract §4e](unified-persistence/conformance-and-capabilities.md)).

```java
EObject loaded = findByIdInContents(books, "1");
EObject author = EcoreUtil.resolve((EObject) loaded.eGet(bookAuthor), resourceSet);
```

Nested containment children carry cross-resource references just as roots do —
the earlier limitation (a post-save rewrite that only covered the root object's
references, a workaround for
[emf.codec#50](https://github.com/eclipse-fennec/emf.codec/issues/50)) is gone
since #116. The codec decides per reference while writing.

### The reference key `_ref`

A stored reference is a small sub-document, and the target sits under `_ref`:

```json
{ "_id": "b1", "_type": "urn:library#//Book",
  "author": { "_type": "urn:library#//Author", "_ref": "/Author#a1" } }
```

The codec's own default for that key is `$ref` — the JSON Reference convention,
and unusable here. **MongoDB reserves `$ref` for DBRefs** and requires a `$id`
beside it; every root is saved with a `ReplaceOneModel`, and a replacement
document is exactly the write the server validates, so a bare `$ref` fails the
whole batch with *The DBRef `$ref` field must be followed by a `$id` field*
(error code 55). The Mongo backend therefore pins `_ref`
(`MongoPersistenceConstants.REF_FIELD`) alongside the `_id` and id-format
settings it already pins — one setting for both directions, so reads use the key
writes produced.

MongoDB 5.0 relaxed `$`-prefixed field names, so a `$ref` written by an earlier
Fennec version was **accepted on a 5.0+ server and rejected on a 4.x one** —
which is why this surfaced late ([#277](https://github.com/eclipse-fennec/emf.persistence-jpa/issues/277)).

> **Upgrading: documents written before the fix carry `$ref`.** Reads match the
> configured key exactly, so on such a document the reference decodes as **absent**
> — the object loads, the reference is silently empty. There is no automatic
> fallback. If you have data from a 5.0+ deployment, rewrite the key before
> upgrading. `$rename` does not cover it: references also sit inside embedded
> children and arrays, so the rewrite has to walk each document — read it, replace
> every `$ref` field name with `_ref` at any depth, write it back. Collections
> whose objects have no non-containment references, and any data written on a 4.x
> server (where the save always failed), are unaffected.

## Cross-document ownership

Containment means ownership, and that holds across document boundaries: delete a
root, or drop a containment subtree and save, and the cross-document children go
with it — transitively, including a child that hung off an intermediate node the
update removed.

Two mechanisms are behind it, because the two situations know different things:

- **Delete** can rediscover what a root owns by walking it, so it needs no stored
  state. An unresolved proxy already carries collection and id in its URI, so most
  of the walk costs no queries at all.
- **Update** cannot: a dropped subtree is gone from the graph. So one record per
  owned child document is kept in the `_fennec_ownership` collection, keyed by the
  child. That key is what makes **re-parenting** correct — handing a child to
  another owner rewrites the record, and the former owner leaves it alone — and it
  makes the store enforce EMF's rule that a child has exactly one container.

You never write to `_fennec_ownership` yourself; it is backend bookkeeping, kept
out of your documents on purpose so the document shape stays exactly what the codec
produces.

### The timing guarantee

The owner is written first, the release follows. On MongoDB as a **replica set**
the two are atomic and there is nothing to observe in between. On the
PostgreSQL-backed **gateways** (FerretDB, DocumentDB) there are no multi-document
transactions, so a crash between the steps leaves the child document behind, and a
query over that child's collection would return it until it is cleaned up.

The state converges either way, because the record still names an owner that no
longer claims the child. The next save of that owner reconciles it. For an owner
that is never saved again, sweep explicitly:

```java
Resource resource = resourceSet.createResource(URI.createURI("mongodb://app/Library"));
long reclaimed = ((OwnershipMaintenance) resource).sweepOwnership();
```

It is idempotent, scoped to the owners of that one collection, and finds nothing on
a healthy store — so running it on a transactional deployment is harmless but
pointless.

### One limit worth knowing

Moving a containment child into a **different resource** and then saving only the
**old** resource deletes the child. That save sees a subtree it used to own and no
longer does, and it cannot know that another resource has taken it over in memory.
Cross-resource changes require saving both resources — standard EMF practice — but
here the price of forgetting is a deleted child rather than a stale reference.

Re-parenting *within* one save is correct, and so is re-parenting where the new
owner is saved first.

## Mixing JPA and MongoDB in one ResourceSet

Both backends can be mounted into one `ResourceSet` — this is verified by
`MixedBackendResourceSetTest` in the TCK:

```java
resourceSet.getResourceFactoryRegistry().getProtocolToFactoryMap()
        .put("jpa", new JPAResourceFactory(entityManagerFactory));
resourceSet.getResourceFactoryRegistry().getProtocolToFactoryMap()
        .put("mongodb", new MongoResourceFactory(database, metadataService, null));
```

Directionality is asymmetric by construction:

- A **Mongo document can reference a JPA-persisted object** — Mongo stores
  references as URIs, so a `jpa://…#<id>` proxy resolves through the shared
  ResourceSet into the JPA backend. A single many-valued reference may even
  mix JPA and Mongo targets.
- A **JPA row cannot reference a Mongo document** — JPA stores
  non-containment references as foreign keys and can only point at rows of
  its own database.

## Error handling and diagnostics

Identical contract to the JPA backend (see
[Getting Started — Error handling](getting-started.md#error-handling-and-diagnostics)):
failures in `load`/`save`/`delete` surface as `java.io.IOException` with the
driver exception as cause, and the resource populates EMF's standard
channels — `getErrors()` for fatal problems, `getWarnings()` for non-fatal
anomalies (e.g. a URI without a collection segment, or a proxy fragment that
could not be resolved). Both lists are cleared at the start of every
operation.

## What is not (yet) supported

Honest gap list compared to the JPA backend, based on what the TCK actually
verifies:

- **`save` is not transactional.** Each `save` is one `bulkWrite` of
  upserts, without rollback across documents or resources. Multi-document
  transactions exist only as a command bracket (`begin()`, see the
  [capability matrix](#capability-matrix)), on a replica set or mongos —
  FerretDB and a standalone MongoDB refuse it with a `Diagnostic`.
- **Id generation only for String ids** (`ObjectId` hex). Numeric ids must
  be assigned by the application.
- **`count()`/`exist()` are collection-wide** and ignore the URI id segment.
- **No eorm-style tuning** — fetch/batch/column configuration from the JPA
  backend has no Mongo counterpart (page size for load/stream is the only
  knob).
- **Cross-document containment children are not covered by queries** —
  filters over such a path are refused, since the query layer assumes
  containment is embedded. Their *lifecycle* is covered, see
  [Cross-document ownership](#cross-document-ownership).
- `updateDefaultOptions` on the resource is a no-op (as in the JPA backend).

Both backends pass the same backend-agnostic TCK
(`AbstractPersistenceTCK`): attribute round trips, containment, single- and
many-valued non-containment references, bidirectional references,
`PersistenceResource` operations, id generation write-back, Java `Stream`
and `PushStream` — so within the supported feature set the behaviour is
interchangeable.

## Next steps

- [Getting Started](getting-started.md) — the JPA paths and general Resource usage
- [Configuration Reference](configuration-reference.md) — full property catalogue, liveness keys, load/save options
- Connection Liveness — the "registered means working" concept
