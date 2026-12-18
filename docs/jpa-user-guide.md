# JPA User Guide

Day-to-day reference for working with Fennec Persistence JPA once your
persistence unit is up and running. It covers the `jpa://` URI scheme, CRUD and
query patterns through the EMF `Resource` API, load/save options, the eorm
mapping semantics, type converters, and what the lazy persistence-unit
lifecycle means for consuming code. Setup and bootstrapping are covered in
[Getting Started](getting-started.md) and are not repeated here.

## Contents

1. [The `jpa://` URI scheme](#the-jpa-uri-scheme)
2. [Working with persistence resources](#working-with-persistence-resources)
3. [Load and save options](#load-and-save-options)
4. [eorm mappings — how Ecore becomes a schema](#eorm-mappings--how-ecore-becomes-a-schema)
5. [Type converters](#type-converters)
6. [The persistence-unit lifecycle from a consumer's view](#the-persistence-unit-lifecycle-from-a-consumers-view)
7. [Liveness-gated DataSources](#liveness-gated-datasources)

## The `jpa://` URI scheme

Every JPA-backed resource is addressed by a URI of the form:

```
jpa://<unitName>/<EntityName>[#<id>]
```

| Part | Meaning |
|------|---------|
| authority (`<unitName>`) | The persistence-unit name — matched against the `osgi.unit.name` service property of the unit (the `persistenceUnitName` you configured) |
| last segment (`<EntityName>`) | The entity alias — the name of the mapped EClass |
| fragment (`#<id>`) | Optional: a single object's EMF id (the value of its EID attribute) |

Examples:

```
jpa://library/Book          all books (one resource per entity type)
jpa://library/Book#42       the book with id 42
jpa://crm/Contact           a different unit, a different database
```

In OSGi, one single whiteboard `Resource.Factory` serves the entire `jpa`
scheme and dispatches by the URI authority to the matching persistence unit —
you never register a factory yourself, you only need a `ResourceSet` (see
[OSGi architecture](osgi-architecture.md)). A URI naming an unknown unit still
yields a resource, but every operation on it fails with a diagnostic naming
the missing unit — there is no silent fallback.

In the non-OSGi path you wire the factory once, as shown in
[Getting Started](getting-started.md):

```java
resourceSet.getResourceFactoryRegistry().getProtocolToFactoryMap()
        .put("jpa", new JPAResourceFactory(emf));
```

Everything below is identical for both paths.

## Working with persistence resources

### Loading all instances of a type

```java
Resource books = resourceSet.createResource(URI.createURI("jpa://library/Book"));
books.load(null);
for (EObject book : books.getContents()) {
    // ...
}
```

`load(...)` itself is deliberately cheap: it only marks the resource loaded and
remembers the options. The actual `SELECT e FROM Book e` runs on the first
`getContents()` access. This matters for proxy resolution — resolving a single
cross-reference into a `jpa://` resource never materialises the whole target
table (issue #17). A load failure on deferred population surfaces as an EMF
`WrappedException` from `getContents()` and is recorded in
`resource.getErrors()`.

### Loading a single object by id

Use the id as the URI fragment and let the `ResourceSet` resolve it — this
issues exactly one `em.find`:

```java
EObject book = resourceSet.getEObject(
        URI.createURI("jpa://library/Book#42"), true);
```

The resolved object is cached in the resource's contents, so repeated access
does not hit the database again. The same mechanism resolves the proxy URIs
that lazy non-containment references carry
(`jpa://library/Book#//author/id/42` — see
[How references are loaded](getting-started.md#how-references-are-loaded-lazy-by-default)).

### Saving — upsert semantics

```java
Resource books = resourceSet.getResource(URI.createURI("jpa://library/Book"), true);
EObject book = books.getContents().get(0);
book.eSet(titleFeature, "New title");
books.save(null);
```

`save` runs one transaction over the resource contents. Per object:

- **Existing row** (the object carries a non-default id and a row with that id
  exists): the current attribute and containment-reference state is copied
  onto the managed instance — an UPDATE.
- **New object** (no id, or id is `0`/empty): `em.persist` — an INSERT.
  Sequence-generated ids are written back onto your EObject after commit, so
  the saved object always carries its id.
- Non-containment references that are still unresolved proxies are left
  alone — a proxy always represents an existing row and is never re-persisted.
- A non-containment reference to an object outside the save that is in no
  resource, or that has no id yet because its own resource is not saved, refuses
  the save with an error diagnostic before anything is written (#352) — it used
  to be written as a NULL foreign key. Save the target's resource first, or save
  through the repository.
- A bidirectional pair is stored once — one foreign key or one join row. Saving
  either end of an n:m writes the link; of a one-to-many only the end holding the
  foreign key does. Portable code saves every resource an end lives in
  ([contract §4e](unified-persistence/conformance-and-capabilities.md)).

Plain `DynamicEObjectImpl` objects (e.g. loaded from XMI) are converted to
managed dynamic entities transparently during save.

### Deleting

```java
books.load(null);
books.delete(null);   // removes every entity currently in getContents()
```

To delete a subset, load, remove the objects you want to keep from
`getContents()`, then call `delete`. To delete a single object, resolve it via
its id fragment into a fresh resource and delete that resource.

An object that a foreign key still points at is refused by the database, reported with
`CODE_REFERENTIAL_INTEGRITY`; join rows naming the object as the target of an n:m are
deleted with it. `Options.OPTION_DELETE_CLEAR_REFERENCES` sets the referring foreign keys to
NULL and deletes the join rows first, in the same transaction — a required single-valued
reference (`lowerBound >= 1`) still refuses. `OPTION_DELETE_IGNORE_REFERENCES` is not served
here: the foreign keys forbid a dangling reference, and the option is refused with a diagnostic
([contract §4c](unified-persistence/conformance-and-capabilities.md)).

### Count, exist and streaming

`JPAResourceImpl` implements `PersistenceResource` and `StreamingResource`
from `org.eclipse.fennec.persistence.resource`, adding queries beyond the
plain `Resource` contract:

```java
import org.eclipse.fennec.persistence.resource.PersistenceResource;
import org.eclipse.fennec.persistence.resource.StreamingResource;

PersistenceResource pr = (PersistenceResource) books;
long total   = pr.count();     // SELECT COUNT(e) — no rows materialised
boolean any  = pr.exist();     // count() > 0

StreamingResource sr = (StreamingResource) books;
try (Stream<EObject> stream = sr.stream()) {
    stream.filter(b -> /* ... */ true).forEach(this::process);
}
```

`stream()` reads rows one by one from an open scrollable JDBC cursor instead
of materialising the full result list — suitable for tables that do not fit in
memory. The cursor, `EntityManager` and unit lease stay open until the stream
is closed, so always use try-with-resources. `Options.OPTION_PAGE_SIZE` is
applied as the JDBC fetch size.

### Error handling

All failures in `load`/`save`/`delete`/`count` surface as `IOException` with
the causing `PersistenceException`, plus per-problem detail in
`resource.getErrors()` and `resource.getWarnings()`. See
[Error handling and diagnostics](getting-started.md#error-handling-and-diagnostics)
for the pattern.

## Load and save options

Options are passed through the standard EMF `options` map — per call
(`resource.load(options)`) or globally
(`resourceSet.getLoadOptions()` / `getSaveOptions()`). Constants live on
`org.eclipse.fennec.persistence.Options`:

```java
import org.eclipse.fennec.persistence.Options;

Map<Object, Object> options = new HashMap<>();
options.put(Options.OPTION_PAGE_SIZE, 1000);              // load: paginate the SELECT
options.put(Options.READ_FILTER_ECLASS, myEClass);        // load: restrict to an EClass
options.put(Options.OPTION_TABLE_NAME, "MY_TABLE");       // load/save: override table
options.put(Options.OPTION_CACHE_NEW_OBJECTS, Boolean.FALSE); // save: skip L2 cache
resource.load(options);
```

The full table with value types and semantics is in the
[Configuration Reference](configuration-reference.md#resource-load-and-save-options).
Two of them deserve a note here:

- `OPTION_PAGE_SIZE` keeps memory flat for large tables by iterating
  `setFirstResult`/`setMaxResults` pages; for truly unbounded data prefer
  `stream()` (above).
- `OPTION_CACHE_NEW_OBJECTS = FALSE` is the bulk-insert knob: freshly
  persisted objects are not registered in EclipseLink's shared identity map,
  which avoids growing the second-level cache during mass writes.

## eorm mappings — how Ecore becomes a schema

The `EntityMappings` (eorm) model is the single source of truth for how each
EClass maps to the database — whether it was auto-generated by `EntityMapper`
or loaded from a pre-serialized `.eorm` file (see
[Mapping strategies](getting-started.md#mapping-strategies--generate-or-pre-serialize)).
The generator walks the EClasses through a processor chain and emits:

| Ecore element | eorm mapping | Relational result |
|---------------|--------------|-------------------|
| `EClass` | `Entity` | One table per entity (subject to the inheritance strategy) |
| single-valued `EAttribute` | `Basic` + `Column` | A column, type-converted via the `ConverterService` |
| many-valued `EAttribute` | `ElementCollection` | A collection table |
| single-valued `EReference` | `OneToOne` (or `ManyToOne` for the single side of a bidirectional pair) | FK column |
| many-valued `EReference` | `OneToMany` / `ManyToMany` | FK in the target table or a join table |
| containment `EReference` to a class outside the unit | `Basic` + `Lob`, converter `containedObject(s)` | One CLOB column holding the child as XMI — see [A containment child from outside the unit](#a-containment-child-from-outside-the-unit) |

### Which features are stored

The generator maps the persisted form the model itself declares — exactly what XMI writes
(issue #363). `transient` takes a feature out; nothing else does:

| Feature | Mapped? |
|---|---|
| plain feature | yes |
| `transient` (derived or not) | no |
| `derived` and/or `volatile`, **not** transient, changeable | **yes** |
| `derived` and/or `volatile`, not changeable | no — a computed value could never be read back |

The third row is where a model keeps state behind a computed view. The GeoJSON model
(`org.geojson.model`) stores a geometry's coordinates in the volatile, derived `data`
attribute and exposes them as the transient `coordinates` objects; the column is `data`.
The idiom for a purely computed feature — `derived volatile transient`, as the
[query-backed derived references](unified-persistence/query-derived-references.md) are — is
not mapped. The MongoDB backend applies the same rule.

An **unsettable** single-valued attribute keeps its set state (issue #404): an unset one is
stored as `NULL` and read back unset, a set one is stored with its value — also when that value
is the default, such as the first literal of an enum or `0` of an `EInt`, which `eGet` answers
for an unset feature as well. A primitive unsettable attribute gets a column of its wrapper type
for this, since EclipseLink reads a `NULL` into a primitive as `0`. The one state a single column
cannot carry is an unsettable attribute explicitly set to `null`: it reads back unset. On MongoDB
an unset feature is a missing field, and a set default is written.

### Id handling

Every persistent EClass needs a primary key. The generator resolves it in this
order:

- **EID attribute** (`iD="true"` in the Ecore) — becomes the PK column. In
  non-strict mode (the default), numeric id types get a `SequenceGenerator`
  and `String` ids get a UUID `GeneratedValue`, so unset ids are generated on
  insert. An id value of `0` (numeric) or `""` (String) counts as "unset".
- **Composite ids** — multiple id attributes or a reference-based id class are
  detected and mapped as composite keys.
- **No id at all** — a synthetic `pk_<ClassName>` column with a sequence
  generator is added. The model has no feature for it, so the key rides on an adapter of the
  loaded object (issue #184). It stays with that object through save and delete: a loaded
  container can be saved with children edited, added or removed, or deleted with all of them,
  and a child without an id is recognised by that key (issue #403). An `EcoreUtil.copy` of a
  loaded object is a new object to the store — the copy does not carry the key.

In `strict` mode no generators are invented — names and ids are taken as-is
(useful when mapping onto an existing schema). An id attribute that declares how its key is
assigned — the `generated` detail of the
[database names](#mapping-onto-an-existing-schema) — is mapped as declared in either mode.

### Table and column names

A table is named after its EClass, a column after its feature. The JPA attribute name is always
the feature name.

The two are **not cased alike**: table names are upper-cased, column names keep the feature name
as written. Every derived name is emitted unquoted:

| Element | Derived name | `Person` with `id`, `firstName` |
|---|---|---|
| table | EClass name, upper-cased | `PERSON` |
| column of an attribute | feature name, verbatim | `id`, `firstName` |
| `@Version` column | attribute name, upper-cased | `VERSION` |
| many-valued attribute | table `<ECLASS>__<FEATURE>`, value column `VAL_<FEATURE>` | `PERSON__NICKNAMES`, `VAL_NICKNAMES` |
| foreign key of a single-valued reference | `<TARGET>_<ID>`, upper-cased, one per key column of the target (the feature name in `strict` mode) | `ADDRESS_ID`; `LOT_PLANT`, `LOT_LOTNO` for a composite key |
| foreign key of a single-valued reference that would share its column with another reference of the class | the feature name, as in `strict` mode | `source`, `target` for two references to `Ref` |
| join table of a many-valued reference | `<OWNER>__<TARGET>`, upper-cased | `PERSON__TAG` |
| columns of a join table | the key columns of both sides; the target's prefixed with `<TargetClass>_` where the name is taken | `id`, `Tag_id` |
| list order column | `<FEATURE>_ORDER`, upper-cased | `TAGS_ORDER` |
| synthetic key of a class without id | column `PK_<CLASSNAME>` | `PK_LOGBOOK` |
| sequence of a generated id | `SEQ_<CLASS>_<ID>_ID` | `SEQ_PERSON_ID_ID` |
| table or column whose name is a reserved word | the derived name with `_` appended | `ORDER_`, `value_` |

Since nothing is quoted, the database folds the names by its own rule — H2 and Oracle to upper
case, PostgreSQL to lower case, MariaDB keeps them. `firstName` is therefore the column
`FIRSTNAME` on H2 and `firstname` on PostgreSQL. A schema created outside the unit
(`ddl-generation=none`) matches the derived mapping when it is written unquoted too:

```sql
CREATE TABLE person (id VARCHAR(255) PRIMARY KEY, firstname VARCHAR(255), lastname VARCHAR(255));
```

**Two references to one class.** `<TARGET>_<ID>` is the same column for every reference of a
class to that target: `Walk.source` and `Walk.target`, both to `Ref`, would both be `REF_ID`
(issue #438). Such references are named after their feature instead — `source` and `target`,
`<feature>_<key column>` for a composite key — and each is reported as an info diagnostic. A
reference that shares its column with nothing keeps `<TARGET>_<ID>`. A reference a subclass
declares beside an inherited one to the same target gives way; the inherited one keeps its name.
Declared join columns are taken as they are.

A many-valued containment keeps its foreign key in the table of the contained class, named
after the owner: `<owner>_id`, lower-cased. Two containments of one class whose targets share a
table — `Walk.xs` and `Walk.ys`, both of `Ref` — get `<owner>_<feature>_id` each (`walk_xs_id`,
`walk_ys_id`), in `strict` mode as well; a single one keeps `<owner>_id`. Two maps with the same
entry class are the common case, and each keeps its own "one key, one entry" constraint.

**Reserved words.** A derived table or column name that one of the supported databases — H2,
PostgreSQL, MariaDB — refuses unquoted gets `_` appended: the attribute `value` is stored in the
column `value_`, the class `Order` in the table `ORDER_` (issue #399). The rule is the same on
every database, so a model has one schema wherever it runs, and each escaped name is reported as
an info diagnostic naming the element and the databases that reserve it. The attribute and entity
names stay as they are; queries address `value` and `Order`.

Tables and columns are told apart: MariaDB reads `position (` as a function call, so a class
`Position` gets the table `POSITION_`, while an attribute `position` keeps its column. The word
lists (`org.eclipse.fennec.persistence.helper.ReservedWords`) are measured against the databases,
not copied from their manuals, and the TCK measures them again on every flavor.

A declared name is never escaped — an eorm `Column.name` or `Table.name`, a
[database name](#mapping-onto-an-existing-schema), the fixed `MAP_KEY`/`MAP_VALUE` of a map entry.
When it is reserved on the database the unit runs on, the deployment fails with an error naming
entity and attribute, before any DDL; on a database whose words are not known (Oracle, MySQL) a
name reserved on a known one is a warning. A `strict` mapping escapes nothing either.

A store created before the escape holds such a column under its old name — MariaDB accepted
`value`, H2 never did. `create-or-extend-tables` adds the escaped column next to it, and the old
values are no longer read; rename the column, or declare its old name as a database name.

A schema whose names do not follow this derivation is mapped either with database names declared
on the model (see [Mapping onto an existing schema](#mapping-onto-an-existing-schema)) — what the
schema import writes — or with a pre-serialized `.eorm` that names its tables and columns (see
[Mapping strategies](getting-started.md#mapping-strategies--generate-or-pre-serialize)). The
relation columns are read from such an `.eorm` too:

- `joinColumn` on a single-valued reference names the foreign key columns — several of them for a
  composite key of the target, paired with the key columns by `referencedColumnName` (bare or
  `TABLE.column`), or by position where that is missing;
- `joinTable` names the join table, `joinColumn` and `inverseJoinColumn` its two sides the same
  way.

Join columns that do not cover the key they refer to — one column too few, or a
`referencedColumnName` that is no key column — fail the deployment with an error diagnostic
naming the reference: such a mapping would store a partial key. Without join columns the derived
names above apply.

A `.eorm` serialized by an earlier generator differs in two places, and both now take effect:

- its join tables name columns the runtime never used (`PERSON_ID`, `TAG_ID` instead of the key
  columns `id`, `Tag_id`) — they are honoured now, so the unit expects columns the existing join
  table does not have;
- a reference to a class with a composite key carries a join column for the first key column only,
  which now fails the deployment.

Regenerate such a file, or rename its join columns to what the table actually holds. Mappings
derived at runtime — the default — keep their columns, with one exception: a reference to a class
with a composite key gains the key columns it was missing. Rows written before hold only the
first key column, which never identified the target; such references have to be set and saved
again.

The provider does not read every construct of the eorm vocabulary. What it does not read is
reported rather than ignored: an `embedded-id` or an `id-class` changes what the key is and fails
the deployment with an error (declare one `id` per key attribute instead); an `index` or a
`table-generator` leaves the stored values alone and is reported as a warning.

`ExtendedMetaData` `name` annotations are **not** used for table and column names unless
`useNamesFromExtendedMetaData` is enabled (`EntityMapper.setUseNamesFromExtendedMetaData(true)`,
or `fennec.jpa.eorm.useNamesFromExtendedMetaData=true` on the mapping configuration). Such a name
describes an XML/JSON serialization and need not be a SQL identifier — the GeoJSON member
`marker-color` is not. When a model carries names the mapping leaves unused, they are reported once
per EClass, as an info. One that reads as an escape from a reserved word (`user` → `userName`)
is no longer needed for that: the derived name is escaped anyway (`user_`).

The ways to give a column a name of its own:

- an explicit `Column.name` in the eorm mapping,
- the `columnName` of the [database names](#mapping-onto-an-existing-schema), taken literally,
- `useNamesFromExtendedMetaData` for models whose annotated names are database names,
- `delimited-identifiers` in the eorm `persistence-unit-defaults`, which quotes every identifier.
  The names then keep their case exactly as derived — `PERSON` and `firstName` — so a schema
  created outside the unit has to quote them the same way.

### Mapping onto an existing schema

A model can state where it lives in an existing schema. The derived mapping takes these
**database names** literally — no case change, no reserved-word escape — and keeps deriving
everything the model does not state. The schema import (`DatabaseEcoreParser`) writes them, so an
imported model maps back onto its database with `ddl-generation=none`; a hand-written model can
carry them just as well. The names are EAnnotation details, source
`http://eclipse.org/fennec/persistence/database` (constants and accessors in
`org.eclipse.fennec.persistence.helper.DatabaseAnnotations`):

| Element | Detail | Meaning |
|---|---|---|
| EClass | `tableName` | the table or view |
| EAttribute | `columnName` | the column |
| id EAttribute | `generated` | `identity`: the database assigns the key on insert and the mapping reads it back; `none`: the application assigns it. Either way no sequence is invented. |
| single-valued EReference | `joinColumns` | the foreign key columns in the owner's table, comma-separated in key order |
| single-valued EReference | `referencedColumns` | the target columns they refer to, same order — the target's key columns when absent |
| many-valued EReference | `joinTable`, `joinColumns`, `inverseJoinColumns` | the junction table, its columns referring to the reference's owner, and those referring to its target |
| EClass | `readOnly` | `true` for a view |
| EPackage | `schema` / `catalog` | the namespace the package was read from — informational |

Join columns that do not pair up with the referenced key — two columns for a key of one — are an
error diagnostic of the mapping, and the reference gets no join columns. A join column that an
attribute of the same class maps as well — the key column of an identifying relationship, where
`INVOICE_LINE.INVOICE_ID` is part of the key and refers to the invoice — is read through the
reference and written through the attribute. With `generated=identity` H2 hands the key back via
JDBC generated keys, since EclipseLink's `CALL IDENTITY()` no longer exists in H2 2.x.

The import states only what the schema declares. A schema without foreign key constraints — common
for applications that keep relations by naming convention — yields no references, only the key
columns as attributes. Turning such an attribute into a reference is an edit of the model, and the
database names keep it on the same column:

```xml
<!-- imported: the column LOCATIONS_ID as a plain attribute -->
<eStructuralFeatures xsi:type="ecore:EAttribute" name="locationsId" eType="ecore:EDataType http://www.eclipse.org/emf/2002/Ecore#//ELongObject">
  <eAnnotations source="http://eclipse.org/fennec/persistence/database">
    <details key="columnName" value="LOCATIONS_ID"/>
  </eAnnotations>
</eStructuralFeatures>

<!-- edited: a reference on the same column -->
<eStructuralFeatures xsi:type="ecore:EReference" name="location" eType="#//Locations">
  <eAnnotations source="http://eclipse.org/fennec/persistence/database">
    <details key="joinColumns" value="LOCATIONS_ID"/>
  </eAnnotations>
</eStructuralFeatures>
```

Remove the attribute: two writable mappings of one column fail the deployment. A reverse side
(`eOpposite`, many-valued) needs no names of its own. A table without a primary key, and a view, has
no identity the mapping could use yet; it still gets the synthetic key described above (#449).

A column with a fixed value set becomes an `EEnum`, with the database values as the literals'
`literal`. The import reads the value set from the vendor's catalog where it is only there:

| Source | h2 | PostgreSQL | MariaDB / MySQL |
|---|---|---|---|
| enumeration type | inline `ENUM('a', 'b')`, one `EEnum` per column | `CREATE TYPE … AS ENUM`, one `EEnum` per type, shared by its columns | `ENUM('a', 'b')`, one `EEnum` per column |
| `CHECK (col IN ('a', 'b'))` on a character column | yes | yes | yes |

A `CHECK` is used only in the shape the vendor renders a plain `col IN (…)` as; a clause like
`col IN ('a', 'b') AND other < 10`, two lists for one column, or a list of numbers leave the column
as it is. Each enumeration found this way is reported as an INFO diagnostic, and a product other
than these three gets the generic type mapping. A nullable enumeration column becomes an
**unsettable** attribute: an `EEnum` has no null, so a NULL row reads as unset and an unset
attribute is written as NULL.

A column that looks like a boolean emulation — `CHAR(1)` with `CHECK (… IN ('Y', 'N'))`, or a
number restricted to `0` and `1` — keeps its enumeration or number type and is reported as an INFO:
an `EBoolean` would need a value conversion the mapping does not offer.

On PostgreSQL a column of an `ENUM` type can be read but not yet written: the literal is bound as
`varchar`, which PostgreSQL does not cast to the enum type (#450).

A join table is used by the name the mapping gives it, like an entity table. Derived join tables
are upper-cased already; a hand-written `.eorm` whose join table is named in lower case now
addresses that name instead of its upper-cased form — the same table on H2 and PostgreSQL, which
fold unquoted names, and the right one on MariaDB.

A table or column name that is no regular identifier (a letter or `_`, then letters, digits, `_`,
`$`) and is not delimited fails the deployment of the unit with an error diagnostic naming entity,
attribute and column. It would otherwise break the `CREATE TABLE`, which
`create-or-extend-tables` swallows, and surface only as a missing table at the first query.

Column facets of a basic attribute are taken from its eorm mapping: `Column.length`,
`Column.columnDefinition`, and a `Lob` marker, which maps a String as CLOB and a `byte[]` as BLOB
(`TEXT`/`BYTEA` on PostgreSQL). Without them a String column gets the platform default —
`VARCHAR(255)` on PostgreSQL.

A derived mapping takes these facets from the persistence annotation of the attribute, which the
generator writes into the eorm:

```xml
<eStructuralFeatures xsi:type="ecore:EAttribute" name="geometry" eType="ecore:EDataType http://www.eclipse.org/emf/2002/Ecore#//EString">
  <eAnnotations source="https://eclipse.org/fennec/persistence">
    <details key="lob" value="true"/>
  </eAnnotations>
</eStructuralFeatures>
```

| Key | Value | eorm |
|-----|-------|------|
| `length` | a positive integer | `Column.length` |
| `columnDefinition` | a column definition, e.g. `VARCHAR(2000)` | `Column.columnDefinition` |
| `lob` | `true` / `false` | `Lob` |

A value that cannot be used is reported as a warning diagnostic and left out.

A `TypeConverter` whose values do not fit a regular column declares it with
`isLargeValue(EClassifier)` — a GeoJSON geometry converted to text, say. Such an attribute is then
mapped as a Lob, unless its eorm mapping — written by hand or from the annotation — declares a
length, column definition or Lob of its own; those always win over the converter.

### Containment vs. non-containment

The EMF reference kind drives both cascade and fetch semantics:

| | Containment | Non-containment |
|---|---|---|
| Semantics | Composition — the target is owned | Association — the target is shared |
| Cascade | `ALL` (deleting the parent deletes the children) | `PERSIST`/`DETACH`/`REFRESH`, deliberately **no** `REMOVE` — referenced objects survive parent deletion |
| Fetch default | `EAGER` — children are materialised with the owner | `LAZY` — the slot is filled with an EMF proxy carrying only the id |

The proxy contract for lazy references (single- and many-valued) is described
in [How references are loaded](getting-started.md#how-references-are-loaded-lazy-by-default).

### A containment child from outside the unit

A unit is derived from the classes of one package (or a configured subset). A containment
child whose class is not among them — typically from another package, like a GeoJSON
`Geometry` under a `Shape` of your own model — has no table to go to. It is stored as **one
value of its parent** instead: a CLOB column named after the reference, holding the child's
subtree as XMI (issue #363).

```java
EObject shape = EcoreUtil.create(shapeClass);    // your package
Point point = GeoJsonFactory.eINSTANCE.createPoint();
point.setCoordinates(coordinates);
shape.eSet(geometry, point);                       // containment into org.geojson.model

resource.getContents().add(shape);
resource.save(null);                               // SHAPE.GEOMETRY holds the Point as XMI
```

What this gives you:

- **No foreign package in the unit, no key for the child.** The GeoJSON classes need no table,
  no id and no inheritance mapping (their multiple inheritance could not be mapped anyway).
- **The model's persisted form.** XMI writes every feature that is not transient, so the
  geometry keeps its coordinates (`data`) whatever its type. A cross-reference out of the
  subtree is written as an absolute `href` and reads back as a proxy.
- **Both cardinalities.** A many-valued reference stores its whole list in the one column
  (converter `containedObjects`); no child reads back as `null` or an empty list.
- **Updates by value.** Replacing the child and changing it in place are both written: the
  column is compared, not the child's identity.

What it does not give you:

- **No query into the child.** The column is an atomic value — a predicate on
  `geometry.…` has nothing to address and the query fails with an `IOException` rather
  than answering. `geometry` itself can be tested for `null`.
- **Subtypes from a third package** decode only if that package is in the global
  `EPackage.Registry`; the reference's own package and those of its super types are always
  found.

A child whose class *is* part of the unit keeps its own table, as before. To store such a
child in another format — GeoJSON text instead of XMI, say — register a converter and name it
in the `Convert` of the reference's `Basic` through an `EORMMappingCustomizer` or a
hand-written eorm.

### Cross-document containment, and its one limitation

EMF lets a containment child be a root of its own `Resource` while staying owned by its
parent — containment references have `resolveProxies=true`, so attaching the child
elsewhere keeps the container link. The JPA backend supports that shape:

```java
EObject place = …, point = …;
place.eSet(location, point);

Resource points = resourceSet.createResource(URI.createURI("jpa://app/GeoPoint"));
points.getContents().add(point);          // owned by place AND a root here
Resource places = resourceSet.createResource(URI.createURI("jpa://app/Place"));
places.getContents().add(place);

places.save(null);
points.save(null);                        // either order works
```

What holds:

- **Save order does not matter.** Whichever resource is saved first, the other's save
  updates the existing row instead of trying to insert it again.
- **The child is addressable.** A reference to it resolves, because its URI fragment is
  qualified with the containing reference, which names the target type.
- **Ownership cascades.** Dropping the child from its parent deletes it, transitively.
- **The child's own resource is a first-class entry point.** Loading `jpa://app/GeoPoint`
  hands the child over as a root there.

**The limitation:** after loading the parent alone, `child.eResource()` is the *parent's*
resource, not the child's. A JPA row is identical whether its object was an ordinary
containment child or additionally a resource root — the foreign key is the same — so
nothing on load can tell the two apart. The Mongo backend can, because the parent document
records it with a `{"_ref": …}` marker; JPA has nowhere for that fact to live, and
persisting it in a side table was judged not worth schema the model does not describe.

Practical consequences:

- `child.eResource().save(null)` saves the **parent's** resource. The child is included, but
  so is everything else in it.
- The shape is not persistent: load the parent, save it again, and the child is an ordinary
  containment child. Re-attach it to its own resource to re-establish it.
- Code meant to behave identically on Mongo and JPA should not ask a containment child which
  resource it belongs to — ask its container, or address it by reference.

Recorded as a deliberate divergence in
[Conformance and capabilities](unified-persistence/conformance-and-capabilities.md) §4b.

### Generated models — and mixing them with dynamic classes

A generated EMF model is read back as its generated classes (issue #311): every object a
resource loads or a query returns is an instance of the generated implementation, so a cast
to the generated interface works and the generated operations and derived features are there.
The rule per class:

- a concrete class maps onto what its factory creates — the generated implementation;
- an abstract class onto the implementation the generator emits beside it
  (`<package>.impl.<Name>Impl`), failing that the closest common superclass of its concrete
  subtypes' implementations. A generated class is never mapped onto a dynamic class;
- a dynamic EClass that **extends a generated class** — the mix EMF allows — gets an entity
  class of its own that extends the generated implementation. EMF instantiates such an object
  as the generated implementation carrying the dynamic EClass (`EFactoryImpl.create`), and
  the backend files it under *its* type, not under the implementation's: a `Pond` extending
  a generated `Pool` lands in the pond's table, wherever the object was created;
- dynamic classes referencing generated ones, single- or many-valued, containment or not,
  need nothing special.

The eorm's entity name — the JPQL entity name and the key of every lookup by type — is the
EClass name, not the implementation class's simple name.

A reference typed to a **subtype of a hierarchy** — one whose id is inherited from the root —
is mapped like any other (issue #355; it used to be dropped silently, and read back empty).

### Overriding fetch and batch per reference

Fetch behaviour is recorded on each eorm reference as two attributes — `fetch`
(`EAGER`/`LAZY`) and `batch` — and the type mapping reads exactly these
(issue #17). You control them either by editing a pre-serialized `.eorm`
directly, or via a persistence `EAnnotation` on the Ecore reference that the
generator translates:

```xml
<eStructuralFeatures xsi:type="ecore:EReference" name="tags"
    eType="#//Tag" upperBound="-1">
  <eAnnotations source="https://eclipse.org/fennec/persistence">
    <details key="fetch" value="LAZY"/>
    <details key="batch" value="true"/>
  </eAnnotations>
</eStructuralFeatures>
```

Programmatically (e.g. before calling `EntityMapper.createMappings`):

```java
import org.eclipse.fennec.persistence.Keywords;

EAnnotation annotation = EcoreFactory.eINSTANCE.createEAnnotation();
annotation.setSource(Keywords.PERSISTENCE_ANNOTATION_SOURCE);
annotation.getDetails().put("fetch", "LAZY");
annotation.getDetails().put("batch", "true");
reference.getEAnnotations().add(annotation);
```

Semantics:

- `fetch=EAGER` on a non-containment reference materialises the target(s)
  together with the owner — no proxies. Use it for references you always
  navigate.
- `fetch=LAZY` (the structural default for non-containment) fills the slot
  with lightweight proxies; each element is resolved individually on first
  access.
- `batch=true` on a **lazy many-valued** reference changes the resolution
  strategy: on first access of the collection, all elements are resolved in a
  single `IN` query instead of one `em.find` per element. Use it when you
  usually iterate the whole collection; leave it off when you mostly read ids
  or sizes.
- Inconsistent combinations (e.g. a containment marked `LAZY`) are corrected
  with a diagnostic during type mapping — containment stays eager.

The same annotation source carries further generator hints on EClasses and
attributes: `name` (alias for table/column names), `version` (optimistic-lock
column), `mappedSuperclass="true"`, and `inheritance` =
`SINGLE_TABLE` (default) | `JOINED` | `TABLE_PER_CLASS` on the hierarchy root.

## Type converters

EMF attribute types that have no direct JDBC representation are converted by
the `ConverterService` (`org.eclipse.fennec.persistence.api`). The default
service handles, out of the box:

| Category | Types |
|----------|-------|
| Time API | `LocalDate`, `LocalDateTime`, `LocalTime`, `Instant`, `ZonedDateTime`, `OffsetDateTime`, `Duration` |
| Numbers | `BigDecimal`, `BigInteger` |
| Identifiers / net | `UUID`, `java.net.URI`, `java.net.URL` |
| Arrays | object arrays and primitive arrays (`int[]`, `byte[]`, …) |
| Legacy | `XMLGregorianCalendar` |
| EMF | enums, non-containment EObject values |

Conversion is symmetric: `convertEMFToValue` on write,
`convertValueToEMF` on read. Round-trips preserve the value — an `Instant` or
`UUID` written through a resource comes back `equals()` to the original.
Converters are matched by the attribute's `EDataType` instance type name; the
first converter whose `isConverterForType` returns `true` wins.

### Custom converters

Implement `TypeConverter` and register it:

```java
import org.eclipse.emf.ecore.EClassifier;
import org.eclipse.fennec.persistence.api.TypeConverter;
import org.osgi.service.component.annotations.Component;

@Component
public class MoneyConverter implements TypeConverter {

    @Override
    public String getName() { return "money"; }

    @Override
    public boolean isConverterForType(EClassifier eDataType) {
        return "org.example.Money".equals(eDataType.getInstanceTypeName());
    }

    @Override
    public Object convertEMFToValue(EClassifier eDataType, Object emfValue) {
        return emfValue == null ? null : emfValue.toString();
    }

    @Override
    public Object convertValueToEMF(EClassifier eDataType, Object value) {
        return value == null ? null : Money.parse(value.toString());
    }
}
```

In OSGi the `ConverterWhiteboard` picks up every `TypeConverter` service
dynamically and lists all converter names in its `fennec.persistence.converter`
service property. In the non-OSGi path, extend `DefaultConverterService` and
add your converter to the protected `converters` list before wiring it into
the bootstrap.

### Binding a converter to one attribute

A converter does not have to be found by type. An eorm mapping can name one for
a single attribute, which is the right shape for a transform that is a property
of the column rather than of the type — field-level encryption, say:

```xml
<basic name="detail">
  <feature xsi:type="ecore:EAttribute" href="…#//AbsenceReason/detail"/>
  <convert converter="tt-encrypt"/>
</basic>
```

The name is the one the converter's `getName()` returns. The binding is
authoritative and symmetric (issue #373): the named converter is applied to
that attribute in both directions, whether or not its `isConverterForType`
claims the attribute's `EDataType`, and an enum attribute is converted too —
the converter sees the literal the enum is stored as. A name that resolves to
no registered converter is a mapping error and fails loudly (issue #164),
rather than silently leaving the column unconverted.

A converter bound this way should normally claim **no** type at all
(`isConverterForType` returning `false`): claiming one would also make it the
type-discovered converter for every attribute of that type, and query literals
and parameters are converted by type — so claiming `EString` would transform the
comparison values of every String attribute in the unit, where a
non-deterministic transform never matches and a deterministic one survives only
in equality, never in `LIKE`, ranges or ordering.

## The persistence-unit lifecycle from a consumer's view

In OSGi a configured persistence unit follows a strict pay-per-use lifecycle
(issue #20, details in [OSGi architecture](osgi-architecture.md)): the
heavyweight EclipseLink factory is built on the **first** operation, kept warm
while in use, and closed again after an idle period (default 60 s,
`emfIdleTimeout`). As a resource user you get this for free — every
`load`/`save`/`delete`/`count` internally opens a short lease on the unit and
closes it when the operation ends. Practical consequences:

- The first operation on a cold unit pays the EclipseLink deploy (and DDL, if
  enabled) — expect it to be slower. Subsequent operations run on the warm
  factory.
- After the idle timeout the unit holds no connections, sessions or caches;
  the next operation rebuilds everything transparently. Nothing in your code
  changes — at most you see the deploy cost again.
- A `stream()` holds its lease until the stream is closed — a forgotten
  `close()` keeps the factory open (and its connections allocated)
  indefinitely.
- An embedded H2 closes its database when the last connection closes
  (`DB_CLOSE_DELAY=0`, H2's default). Handed a `DataSource`, EclipseLink holds
  no connection between operations, so without a pool in front the database is
  closed and reopened around every operation, not only after the idle close.
  Besides being slow, H2 2.3 has been seen to lose committed rows of a file
  database in these open/close cycles (issue #316): the store is truncated on
  close, with no write in between. Set `DB_CLOSE_DELAY=-1` in the H2 URL (or use
  a pooled `DataSource`) to keep it open for the lifetime of the framework; a
  unit on an embedded H2 with `DB_CLOSE_DELAY=0` logs a warning at activation.

If you consume the `EntityManagerFactory` service directly (plain JPA interop),
the get/unget window of the service is your lease: do not cache the instance
beyond it. For lower-level code the narrow `JPAUnit` service offers explicit
leases:

```java
import org.eclipse.fennec.persistence.eclipselink.spi.JPAUnit;

try (JPAUnit.Lease lease = unit.lease()) {
    EntityManager em = lease.createEntityManager(); // fresh, per operation
    // ...
}
```

## Liveness-gated DataSources

When the database behind a unit can come and go (network storage, failover),
put the gated-DataSource factory (`persistence.jdbc.gate`) between the raw
`DataSource` and the persistence unit, and target the marker property in the
unit configuration:

```properties
fennec.jpa.dataSource.target=(&(fennec.liveness=checked)(name=mydb))
```

The gate re-registers the upstream `DataSource` only while a probe verifies
the connection. From the consumer perspective: while the database is down, the
gated `DataSource` — and with it the persistence unit and its `JPAUnit`
service — is absent, so `jpa://` operations fail fast with the clear
missing-unit diagnostic instead of hanging on a dead connection. When the
probe succeeds again, the unit reappears and the same URIs work again without
any code change. Probe intervals, thresholds and backoff are configured on the
gate — see [Configuration Reference](configuration-reference.md#connection-liveness).
