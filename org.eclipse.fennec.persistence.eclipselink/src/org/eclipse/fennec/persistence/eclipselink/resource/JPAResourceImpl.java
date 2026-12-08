/********************************************************************
 * Copyright (c) 2026 Contributors to the Eclipse Foundation.
 *
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *   Data In Motion Consulting - initial implementation
 ********************************************************************/
package org.eclipse.fennec.persistence.eclipselink.resource;

import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;
import static java.util.Objects.requireNonNull;

import java.io.IOException;
import java.io.OutputStream;
import java.sql.Clob;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.eclipse.emf.common.util.BasicEList;
import org.eclipse.emf.common.util.EList;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.common.util.WrappedException;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.InternalEObject;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.resource.impl.ResourceImpl;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.util.InternalEList;

import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.fennec.model.command.Command;
import org.eclipse.fennec.model.command.DeleteCommand;
import org.eclipse.fennec.model.command.InsertCommand;
import org.eclipse.fennec.model.command.UpdateCommand;
import org.eclipse.fennec.model.command.UpdateTemplate;
import org.eclipse.fennec.model.expression.Expression;
import org.eclipse.fennec.model.expression.PropertyPath;
import org.eclipse.fennec.model.query.Query;
import org.eclipse.fennec.model.query.QueryFactory;
import org.eclipse.fennec.persistence.Options;
import org.eclipse.fennec.persistence.api.ConverterService;
import org.eclipse.fennec.persistence.converter.DefaultConverterService;
import org.eclipse.fennec.persistence.capabilities.CommandCapabilities;
import org.eclipse.fennec.persistence.capabilities.CommandCapabilitiesBuilder;
import org.eclipse.fennec.persistence.capabilities.CommandFeature;
import org.eclipse.fennec.persistence.capabilities.PersistenceCapabilities;
import org.eclipse.fennec.persistence.capabilities.StoreCapabilities;
import org.eclipse.fennec.persistence.capabilities.StoreCapabilitiesBuilder;
import org.eclipse.fennec.persistence.capabilities.StoreFeature;
import org.eclipse.fennec.persistence.diagnostic.PersistenceDiagnostic;
import org.eclipse.fennec.persistence.eclipselink.copying.ECopier;
import org.eclipse.fennec.persistence.eclipselink.descriptors.EClassDescriptor;
import org.eclipse.fennec.persistence.eclipselink.descriptors.EInstantiationPolicy;
import org.eclipse.fennec.persistence.eclipselink.dynamic.EDynamicHelper;
import org.eclipse.fennec.persistence.eclipselink.dynamic.EDynamicType;
import org.eclipse.fennec.persistence.eclipselink.mappings.EFeatureAccessor;
import org.eclipse.fennec.persistence.eclipselink.mappings.ESyntheticKeyAccessor;
import org.eclipse.fennec.persistence.eclipselink.query.JpaQueries;
import org.eclipse.fennec.persistence.eclipselink.query.JpaQueryPlan;
import org.eclipse.fennec.persistence.eclipselink.query.JpaRepresentativePlan;
import org.eclipse.fennec.persistence.eclipselink.query.JpaQueryProcessor;
import org.eclipse.fennec.persistence.eclipselink.spi.JPAUnit.Lease;
import org.eclipse.fennec.persistence.eclipselink.spi.JPAUnit;
import org.eclipse.fennec.persistence.helper.CompositeIds;
import org.eclipse.fennec.persistence.helper.EMFHelper;
import org.eclipse.fennec.persistence.orm.helper.EORMHelper;
import org.eclipse.fennec.persistence.query.QueryException;
import org.eclipse.fennec.persistence.query.api.CommandResource;
import org.eclipse.fennec.persistence.query.api.QueryProcessor;
import org.eclipse.fennec.persistence.query.api.QueryResult;
import org.eclipse.fennec.persistence.query.api.QueryResultRow;
import org.eclipse.fennec.persistence.query.api.QueryShape;
import org.eclipse.fennec.persistence.query.api.QueryableResource;
import org.eclipse.fennec.persistence.query.support.ChangeTemplates;
import org.eclipse.fennec.persistence.query.support.CommandTransaction;
import org.eclipse.fennec.persistence.query.support.NamedOperations;
import org.eclipse.fennec.persistence.query.support.PersistedQueries;
import org.eclipse.fennec.persistence.query.support.QueryResultRows;
import org.eclipse.fennec.persistence.query.support.QueryResults;
import org.eclipse.fennec.persistence.query.support.RootReferences;
import org.eclipse.fennec.persistence.query.support.ReferenceResolver;
import org.eclipse.fennec.persistence.resource.PersistenceResource;
import org.eclipse.fennec.persistence.resource.StreamingResource;
import org.eclipse.persistence.annotations.BatchFetchType;
import org.eclipse.persistence.config.HintValues;
import org.eclipse.persistence.config.QueryHints;
import org.eclipse.persistence.descriptors.ClassDescriptor;
import org.eclipse.persistence.dynamic.DynamicType;
import org.eclipse.persistence.internal.databaseaccess.DatabasePlatform;
import org.eclipse.persistence.internal.databaseaccess.DatasourcePlatform;
import org.eclipse.persistence.internal.databaseaccess.Platform;
import org.eclipse.persistence.internal.helper.DatabaseField;
import org.eclipse.persistence.jpa.JpaQuery;
import org.eclipse.persistence.mappings.DatabaseMapping;
import org.eclipse.persistence.mappings.ForeignReferenceMapping;
import org.eclipse.persistence.mappings.ManyToManyMapping;
import org.eclipse.persistence.mappings.OneToOneMapping;
import org.eclipse.persistence.queries.DatabaseQuery;
import org.eclipse.persistence.queries.ScrollableCursor;
import org.eclipse.persistence.sessions.Session;
import org.eclipse.persistence.sessions.UnitOfWork;
import org.eclipse.persistence.sessions.server.Server;
import org.eclipse.persistence.tools.schemaframework.FieldDefinition.DatabaseType;

import jakarta.persistence.Cache;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.FlushModeType;
import jakarta.persistence.TypedQuery;

/**
 * EMF Resource backed by JPA/EntityManager.
 * <p>
 * URI scheme: {@code jpa://puName/EntityName}
 * <p>
 * Supports:
 * <ul>
 * <li>{@link #doLoad} — loads all entities of the specified type from the database</li>
 * <li>{@link #doSave} — persists/merges all resource contents to the database</li>
 * <li>{@link #getEObject(String)} — resolves proxy fragments ({@code //refName/idAttr/idValue})</li>
 * <li>{@link #count()} — counts entities of this type</li>
 * </ul>
 *
 * @author Mark Hoffmann
 * @since 13.04.2026
 */
public class JPAResourceImpl extends ResourceImpl implements PersistenceResource, StreamingResource, QueryableResource, CommandResource {

	private static final Logger LOG = Logger.getLogger(JPAResourceImpl.class.getName());

	/** Diagnostic source of this resource layer (issue #19): the bundle namespace. */
	/** Roots per filtered-expand round trip (issue #238). */
	private static final int EXPAND_CHUNK = 256;

	static final String DIAGNOSTIC_SOURCE = "org.eclipse.fennec.persistence.eclipselink";

	private final JPAUnit unit;
	private volatile QueryProcessor queryProcessor = new JpaQueryProcessor();

	/**
	 * The default converter set, shared across resources (stateless lookups). Wiring a
	 * different service through {@link #setConverterService(ConverterService)} matters when
	 * custom converters are registered — the query side must convert literal and parameter
	 * values with the same converters the mapping applied to the columns (issue #164).
	 */
	private static final ConverterService DEFAULT_CONVERTERS = new DefaultConverterService();
	private volatile ConverterService converters = DEFAULT_CONVERTERS;

	/** Options captured by {@link #load(Map)} for the deferred full population. */
	private Map<?, ?> loadOptions;
	/**
	 * {@code true} once {@link #load(Map)} was called — the trigger for deferred population.
	 * Deliberately distinct from EMF's {@code isLoaded}: adding a single keyed-resolved
	 * object to the contents (see {@link #getEObject(String)}) flips {@code isLoaded} via
	 * {@code ContentsEList.loaded()}, which must <em>not</em> cause the whole table to be
	 * loaded on a later {@link #getContents()}.
	 */
	private boolean loadRequested;
	/** {@code true} once the full {@code SELECT e FROM Entity e} population has run. */
	private boolean contentsPopulated;
	/** Re-entrancy guard so internal contents access during population does not recurse. */
	private boolean populating;
	/**
	 * {@code true} once {@link #getEObject(String)} attached a keyed-resolved object to the
	 * raw contents of a not yet populated resource — see {@link #writableContents()}.
	 */
	private boolean resolvedByFragment;
	/**
	 * The entity instances a save created ahead of their own turn, by the plain object they stand
	 * for (issue #381): a new root, and a new list target reached from it. A target is persisted
	 * by the cascade of the object that lists it; a second reference to it, or a reference back
	 * from it, must find that instance rather than convert the object again. Lives for one save.
	 */
	private final Map<EObject, EObject> aheadOfTurn = new IdentityHashMap<>();
	/**
	 * The objects created or reached ahead of their turn that wait for their registration (issues
	 * #406, #409). Registered at once, a target in a cycle would be persisted while an object it reaches
	 * is still being sanitized, and the cascade would meet the plain object; registered once the
	 * root is through, everything it reaches is an entity.
	 */
	private final List<EObject> pendingPersist = new ArrayList<>();
	/**
	 * The references the save swapped on the caller's own objects, to be put back once the
	 * transaction is over (issue #411). An instance of its entity class — a generated object — is
	 * persisted as it is, so sanitizing it replaces the caller's reference to a stored object with
	 * a handle of the save's entity manager: in no resource, refused by the object's own save later
	 * in the same saveAll, and a change of the caller's graph behind its back. Restored in reverse.
	 */
	private final List<Runnable> callerReferences = new ArrayList<>();

	/**
	 * Creates a resource backed by a {@link JPAUnit} — the narrow capability that hands out
	 * fresh {@link EntityManager}s and the EclipseLink server session while keeping the
	 * heavyweight factory private and lazily managed (issue #20).
	 */
	public JPAResourceImpl(URI uri, JPAUnit unit) {
		super(uri);
		this.unit = requireNonNull(unit, "JPAUnit is required");
	}

	/**
	 * Convenience for the non-OSGi / test path: adapts a caller-owned
	 * {@link EntityManagerFactory} as a {@link JPAUnit}.
	 */
	public JPAResourceImpl(URI uri, EntityManagerFactory emf) {
		this(uri, JPAUnit.of(emf));
	}

	/**
	 * Lazy load: marks the resource loaded and remembers the options, but does
	 * <em>not</em> run the full {@code SELECT e FROM Entity e}. The full population is
	 * deferred to the first {@link #getContents()} iteration.
	 * <p>
	 * This keeps demand-load-driven proxy resolution cheap: EMF resolves a proxy via
	 * {@code ResourceSet.getEObject(uri, true)} → {@code getResource(trimFragment, true)}
	 * → {@code demandLoad} → {@code load()}. With eager loading that step materialised the
	 * whole target table before the fragment (which already carries the target id) was ever
	 * looked at. Now {@code load()} is a no-op and the keyed {@code em.find} in
	 * {@link #getEObject(String)} is the only DB round-trip. See issue #17.
	 */
	@Override
	public void load(Map<?, ?> options) throws IOException {
		if (isLoaded) {
			return;
		}
		this.loadOptions = options;
		this.loadRequested = true;
		isLoaded = true;
	}

	/**
	 * Returns the resource contents, running the deferred full population on first access
	 * of a loaded (but not yet populated) resource. Internal callers that must not trigger
	 * the full table load — {@link #getEObject(String)} caching, {@link #populateContents}
	 * itself — use {@code super.getContents()} directly to bypass this hook.
	 */
	@Override
	public EList<EObject> getContents() {
		populateIfNeeded();
		return super.getContents();
	}

	/**
	 * The contents a {@link #save(Map)} or {@link #delete(Map)} works on (issue #307).
	 * <p>
	 * {@code ResourceSet.getEObject(uri, true)} demand-loads the resource — {@code load()} only
	 * marks it loaded — and {@link #getEObject(String)} attaches the resolved object. Iterating
	 * {@link #getContents()} there would run the deferred full population and widen the
	 * resource from "the object I resolved" to "the table": a {@code delete} removed every row.
	 * So once a fragment was resolved and nobody requested the full contents, a write works on
	 * what the resource holds. An explicit {@code load} followed by {@code delete} keeps
	 * removing every entity of the type, and a subset taken through {@code getContents()}
	 * keeps working on that subset.
	 */
	private EList<EObject> writableContents() {
		return resolvedByFragment && !contentsPopulated ? super.getContents() : getContents();
	}

	/**
	 * Runs the deferred full population exactly once for a loaded resource. Guarded against
	 * re-entrancy so that {@code super.getContents()} calls made from within
	 * {@link #populateContents} do not recurse. A load failure surfaces as a
	 * {@link WrappedException} because {@link #getContents()} cannot throw a checked
	 * {@link IOException}; the failure is also recorded in {@link #getErrors()}.
	 */
	private void populateIfNeeded() {
		if (!loadRequested || contentsPopulated || populating) {
			return;
		}
		populating = true;
		try {
			populateContents(loadOptions);
			contentsPopulated = true;
		} catch (IOException e) {
			throw new WrappedException(e);
		} finally {
			populating = false;
		}
	}

	/**
	 * Full population: {@code SELECT e FROM Entity e}, materialising every row of the
	 * target table into this resource's contents. Objects already present (e.g. resolved
	 * earlier by {@link #getEObject(String)}) are kept — incoming rows carrying an EMF id
	 * that is already present are skipped so identity is preserved and no duplicates are
	 * added.
	 */
	private void populateContents(Map<?, ?> options) throws IOException {
		getErrors().clear();
		getWarnings().clear();
		String entityName = getEntityName();
		if (isNull(entityName)) {
			getWarnings().add(PersistenceDiagnostic.warning(DIAGNOSTIC_SOURCE, 
					"Resource URI has no entity segment — nothing to load", getURI()));
			return;
		}
		try (Lease lease = leaseChecked()) {
			ClassDescriptor descriptor = getDescriptor(entityName);
			if (isNull(descriptor)) {
				getWarnings().add(PersistenceDiagnostic.warning(DIAGNOSTIC_SOURCE, 
						"No descriptor found for entity '" + entityName + "'", getURI()));
				return;
			}
			// Use the validated alias from the descriptor to prevent JPQL injection
			String validatedAlias = descriptor.getAlias();
			int pageSize = Options.getPageSize(options);
			try (EntityManager em = lease.createEntityManager()) {
				TypedQuery<?> query = em.createQuery(
						"SELECT e FROM " + validatedAlias + " e", descriptor.getJavaClass());
				if (pageSize > 0) {
					loadPaginated(query, pageSize);
				} else {
					addToContents(query.getResultList());
				}
			} catch (RuntimeException e) {
				getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, 
						"Failed to load entity '" + entityName + "': " + e.getMessage(), getURI(), e));
				throw new IOException("Failed to load resource: " + getURI(), e);
			}
		}
	}

	/**
	 * Opens the per-operation lease on the unit — the single point where an unavailable
	 * persistence unit surfaces. Failures are recorded as an error diagnostic and rethrown
	 * as {@link IOException}, so consumers always get a clear "unit not available" signal
	 * instead of a bare runtime exception (no silent fallback — see issue #20).
	 */
	private Lease leaseChecked() throws IOException {
		try {
			return unit.lease();
		} catch (RuntimeException e) {
			getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, 
					"Persistence unit not available: " + e.getMessage(), getURI(), e));
			throw new IOException("Persistence unit not available for " + getURI(), e);
		}
	}

	private void loadPaginated(TypedQuery<?> query, int pageSize) {
		int offset = 0;
		List<?> page;
		do {
			page = query.setFirstResult(offset).setMaxResults(pageSize).getResultList();
			addToContents(page);
			offset += page.size();
		} while (page.size() == pageSize);
	}

	/**
	 * Appends query results to the raw contents list, skipping any object whose EMF id is
	 * already present (added by an earlier keyed {@link #getEObject(String)} resolution).
	 * Uses {@code super.getContents()} to avoid re-triggering {@link #populateIfNeeded()}.
	 */
	private void addToContents(List<?> results) {
		EList<EObject> raw = super.getContents();
		Set<String> existingIds = new HashSet<>();
		for (EObject eo : raw) {
			// composite-aware dedup key (issue #109): getID alone would collide two
			// rows that differ only in a later id component
			String id = CompositeIds.fragment(eo);
			if (nonNull(id)) {
				existingIds.add(id);
			}
		}
		for (Object obj : results) {
			if (obj instanceof EObject eo) {
				String id = CompositeIds.fragment(eo);
				if (nonNull(id) && !existingIds.add(id)) {
					continue;
				}
				raw.add(eo);
			}
		}
	}

	@Override
	public void save(Map<?, ?> options) throws IOException {
		doSave(null, options);
	}

	@Override
	protected void doSave(OutputStream outputStream, Map<?, ?> options) throws IOException {
		getErrors().clear();
		getWarnings().clear();
		refuseDuplicateIds();
		refuseUnreferenceableTargets();
		saveLeased(options);
	}

	private void saveLeased(Map<?, ?> options) throws IOException {
		try (Lease lease = leaseChecked()) {
			saveWithLease(lease, options);
		}
	}

	/**
	 * Refuses a save whose contents hold two distinct objects with the same id in one type
	 * hierarchy (issue #334). The save upserts by id, so one of them silently overwrote the
	 * other: the caller lost data without a signal. Refused before anything is written.
	 */
	private void refuseDuplicateIds() throws IOException {
		Map<String, EObject> seen = new HashMap<>();
		for (EObject object : writableContents()) {
			Object key = findKey(object);
			if (isNull(key) || (!(key instanceof Object[]) && isDefaultIdValue(key))) {
				continue;
			}
			String identity = hierarchyRoot(object.eClass()).getName() + "#"
					+ (key instanceof Object[] parts ? Arrays.toString(parts) : key);
			EObject previous = seen.putIfAbsent(identity, object);
			if (nonNull(previous) && previous != object) {
				String message = "Save refused: two different objects with the id " + identity
						+ " — the second would silently overwrite the first";
				getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, message, getURI()));
				throw new IOException(message + " (" + getURI() + ")");
			}
		}
	}

	/**
	 * Refuses a save whose objects reference a target outside this save that cannot be referenced
	 * yet (issues #349, #352): one in no resource, or a root that has no id because its own
	 * resource is not saved. The resource is the low-level API and strict, as XMI is with a
	 * dangling href — every object takes care of its own resource and id. Without this the
	 * reference was silently dropped: the foreign key was written NULL. Refused before anything
	 * is written.
	 */
	private void refuseUnreferenceableTargets() throws IOException {
		Set<EObject> tree = new HashSet<>();
		for (EObject root : writableContents()) {
			tree.add(root);
			root.eAllContents().forEachRemaining(tree::add);
		}
		for (EObject object : tree) {
			for (EReference reference : object.eClass().getEAllReferences()) {
				if (reference.isContainment() || reference.isContainer()
						|| !EMFHelper.isPersisted(reference) || !object.eIsSet(reference)) {
					continue;
				}
				Object value = object.eGet(reference, false);
				List<?> targets = value instanceof List<?> list ? list : List.of(value);
				for (Object target : targets) {
					if (!(target instanceof EObject eo) || eo.eIsProxy() || tree.contains(eo)) {
						continue;
					}
					String why = null;
					if (isNull(eo.eResource())) {
						why = "that is in no resource — add it to a resource before saving";
					} else if (isNull(eo.eContainer())) {
						Object key = findKey(eo);
						if (isNull(key) || (!(key instanceof Object[]) && isDefaultIdValue(key))) {
							why = "that has no id yet — save its resource first, which assigns it";
						}
					}
					if (nonNull(why)) {
						String message = "Save refused: " + object.eClass().getName() + " '" + EcoreUtil.getID(object)
								+ "'." + reference.getName() + " references a " + eo.eClass().getName() + " " + why;
						getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, message, getURI()));
						throw new IOException(message + " (" + getURI() + ")");
					}
				}
			}
		}
	}

	/**
	 * Assigns the ids a save would generate, before it runs (issue #350): a UUID for a String id,
	 * the next sequence value for a numeric one — what the mapping's generator would have
	 * written. EclipseLink keeps a preset id rather than generating over it.
	 */
	@Override
	public void assignIds(Collection<? extends EObject> objects) throws IOException {
		try (Lease lease = leaseChecked()) {
			Server server = serverOf(lease);
			if (isNull(server)) {
				return;
			}
			for (EObject object : objects) {
				Object key = findKey(object);
				if (key instanceof Object[] || (nonNull(key) && !isDefaultIdValue(key))) {
					continue;
				}
				List<EAttribute> ids = CompositeIds.idAttributes(object.eClass());
				if (ids.size() != 1) {
					throw new IOException("Cannot assign an id to " + object.eClass().getName()
							+ ": composite ids are assigned, never generated");
				}
				EAttribute id = ids.get(0);
				ClassDescriptor descriptor = server.getDescriptorForAlias(object.eClass().getName());
				if (isNull(descriptor) || !descriptor.usesSequenceNumbers()) {
					throw new IOException("Cannot assign an id to " + object.eClass().getName()
							+ ": its mapping generates none");
				}
				Class<?> type = id.getEAttributeType().getInstanceClass();
				if (type == String.class) {
					object.eSet(id, UUID.randomUUID().toString());
				} else {
					Number next = server.getNextSequenceNumberValue(descriptor.getJavaClass());
					object.eSet(id, EcoreUtil.createFromString(id.getEAttributeType(), String.valueOf(next)));
				}
			}
		} catch (RuntimeException e) {
			throw new IOException("Cannot assign ids: " + e.getMessage(), e);
		}
	}

	/**
	 * The descriptor that manages this very object: the one of its Java class, provided that is
	 * the descriptor of the object's EClass. EMF instantiates a dynamic subtype of a generated
	 * class as the generated implementation carrying the dynamic EClass (issue #311), and that
	 * implementation's descriptor is the supertype's — an object it would file in the wrong table.
	 */
	private static ClassDescriptor descriptorOfInstance(Server server, EObject object) {
		ClassDescriptor descriptor = server.getDescriptor(object.getClass());
		return nonNull(descriptor) && eClassOf(descriptor) == object.eClass() ? descriptor : null;
	}

	private static boolean isEntityInstance(Server server, EObject object) {
		return nonNull(descriptorOfInstance(server, object));
	}

	/**
	 * Whether the owner's mapping stores the containment child encoded in a column of the owner
	 * (issue #363) rather than as a row of its own.
	 */
	private static boolean isContainedObject(Server server, EObject owner, EReference reference) {
		ClassDescriptor descriptor = descriptorOfInstance(server, owner);
		if (isNull(descriptor)) {
			descriptor = server.getDescriptorForAlias(owner.eClass().getName());
		}
		DatabaseMapping mapping = isNull(descriptor) ? null : descriptor.getMappingForAttributeName(reference.getName());
		return nonNull(mapping) && EFeatureAccessor.isContainedObjectMapping(mapping);
	}

	private static EClass hierarchyRoot(EClass eClass) {
		EClass root = eClass;
		while (!root.getESuperTypes().isEmpty()) {
			root = root.getESuperTypes().get(0);
		}
		return root;
	}

	private void saveWithLease(Lease lease, Map<?, ?> options) throws IOException {
		Server server = serverOf(lease);
		// Pre-build the entity factory function once for all objects (avoids lambda allocation per object)
		Function<EObject, EObject> entityFactory = entityFactory(server);
		aheadOfTurn.clear();
		try (EntityManager em = lease.createEntityManager()) {
			em.getTransaction().begin();
			applyCacheNewObjectsOption(em, options);
			try {
				Map<String, EObject> existingRows = loadExistingRows(em, server);
				List<EObject[]> managedPairs = new ArrayList<>();
				List<EObject> updated = new ArrayList<>();
				for (EObject eo : writableContents()) {
					EObject source = nonNull(server) ? toManagedEntity(eo, server, entityFactory) : eo;
					EObject existing = upsert(em, source, eo, server, existingRows);
					if (nonNull(existing)) {
						updated.add(existing);
					}
					if (source != eo) {
						managedPairs.add(new EObject[] { eo, source });
					}
				}
				em.getTransaction().commit();
				// EclipseLink's merge into the shared cache hands an existing owner's list a null
				// for a child inserted in this save, and the cached children keep their old owner —
				// a cached read missed new children (#338). The types of the updated owners and of
				// their contained children leave the cache; the next read builds them from the rows
				evictContainmentTypes(server, updated);
				writeBackGeneratedIds(managedPairs);
			} catch (RuntimeException e) {
				if (em.getTransaction().isActive()) {
					em.getTransaction().rollback();
				}
				getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, 
						"Failed to save resource: " + e.getMessage(), getURI(), e));
				throw new IOException("Failed to save resource: " + getURI(), e);
			}
		} finally {
			aheadOfTurn.clear();
			restoreCallerReferences();
		}
	}

	/** Puts back what the save swapped on the caller's objects (issue #411), last swap first. */
	private void restoreCallerReferences() {
		for (int i = callerReferences.size() - 1; i >= 0; i--) {
			callerReferences.get(i).run();
		}
		callerReferences.clear();
	}

	/**
	 * Loads the rows that already exist for the objects about to be saved, one query per entity
	 * type instead of one per object (issue #226).
	 * <p>
	 * {@code upsert} probes existence with {@code em.find} per root, and the containment
	 * adoption of issue #130 does the same per child — so saving a hundred objects cost a
	 * hundred selects before the first write. Nothing about that logic changes here: the query
	 * below registers the existing rows in the persistence context, and the {@code em.find}
	 * calls then answer from it without going to the database. The batching is therefore
	 * invisible to the code that consumes it, which is why it cannot change its outcome.
	 * <p>
	 * Best-effort by construction: anything it cannot express — a composite key, a type with no
	 * id attribute, an id that is still the type default, a descriptor that does not resolve —
	 * is simply left out and keeps the per-object path. A failure of the warm-up query is logged
	 * and swallowed for the same reason; it is an optimisation, and a save must not fail because
	 * one did not apply.
	 */
	private Map<String, EObject> loadExistingRows(EntityManager em, Server server) {
		Map<String, EObject> existing = new LinkedHashMap<>();
		if (isNull(server) || writableContents().isEmpty()) {
			return existing;
		}
		Map<String, List<Object>> idsByAlias = new LinkedHashMap<>();
		Map<String, String> idAttributeByAlias = new LinkedHashMap<>();
		for (EObject root : writableContents()) {
			collectWarmableIds(root, server, idsByAlias, idAttributeByAlias);
		}
		idsByAlias.forEach((alias, ids) -> {
			if (ids.size() < 2) {
				// a single id is what em.find does well already
				return;
			}
			try {
				for (Object row : em.createQuery("SELECT e FROM " + alias + " e WHERE e."
						+ idAttributeByAlias.get(alias) + " IN :ids")
						.setParameter("ids", ids)
						.getResultList()) {
					if (row instanceof EObject entity) {
						existing.put(rowKey(alias, findKey(entity)), entity);
					}
				}
			} catch (RuntimeException e) {
				LOG.log(Level.FINE, e,
						() -> "Could not preload existing rows for '" + alias + "'; falling back to per-object lookup");
			}
		});
		return existing;
	}

	/** The lookup key of a preloaded row: its entity alias plus its primary key. */
	private static String rowKey(String alias, Object id) {
		return alias + '#' + id;
	}

	/** Collects the id of {@code object} and of its containment tree, grouped by entity alias. */
	private void collectWarmableIds(EObject object, Server server,
			Map<String, List<Object>> idsByAlias, Map<String, String> idAttributeByAlias) {
		EClass eClass = object.eClass();
		EAttribute idAttribute = eClass.getEIDAttribute();
		if (nonNull(idAttribute) && !CompositeIds.isComposite(eClass)
				&& nonNull(server.getDescriptorForAlias(eClass.getName()))) {
			Object id = object.eGet(idAttribute);
			if (nonNull(id) && !isDefaultIdValue(id)) {
				idsByAlias.computeIfAbsent(eClass.getName(), key -> new ArrayList<>()).add(id);
				idAttributeByAlias.put(eClass.getName(), idAttribute.getName());
			}
		}
		for (EObject child : object.eContents()) {
			collectWarmableIds(child, server, idsByAlias, idAttributeByAlias);
		}
	}

	/**
	 * INSERT or UPDATE — chosen explicitly instead of relying on {@code em.merge} which
	 * does not cope well with detached graphs that contain our AP-46 lazy-proxies: merge
	 * cascades into the proxies and tries to INSERT them as new entities.
	 * <p>
	 * Strategy: if the entity has an id and a row exists, copy the source's attribute
	 * and (containment/explicit non-proxy) reference state onto the managed existing
	 * entity; otherwise persist the source as new. Non-containment references whose
	 * value is still an {@link EObject#eIsProxy() unresolved proxy} are left alone —
	 * the existing row's FK already points where the proxy points.
	 */
	private EObject upsert(EntityManager em, EObject source, EObject original, Server server,
			Map<String, EObject> existingRows) {
		pendingPersist.clear();
		EObject existing = upsertRow(em, source, original, server, existingRows);
		for (EObject pending : pendingPersist) {
			// a many-to-one has no cascade: what only it reaches is registered explicitly
			if (!em.contains(pending)) {
				em.persist(pending);
			}
		}
		pendingPersist.clear();
		return existing;
	}

	private EObject upsertRow(EntityManager em, EObject source, EObject original, Server server,
			Map<String, EObject> existingRows) {
		ClassDescriptor descriptor = nonNull(server)
				? server.getDescriptorForAlias(source.eClass().getName())
				: null;
		if (isNull(descriptor)) {
			em.merge(source);
			return null;
		}
		Object id = findKey(source);
		if (isNull(id) || (!(id instanceof Object[]) && isDefaultIdValue(id))) {
			aheadOfTurn.put(original, source);
			sanitizeNonContainmentReferences(source, original, server, em);
			adoptExistingContainmentChildren(source, server, em);
			em.persist(source);
			return null;
		}
		// the batched preload of issue #226 answers this for the common case; em.find remains
		// the fallback for everything it could not express (composite keys, single objects,
		// types it could not resolve) — and it must stay, because a row can also be created
		// between the preload and here
		Object existing = existingRows.get(rowKey(source.eClass().getName(), id));
		if (isNull(existing)) {
			existing = em.find(descriptor.getJavaClass(), id);
		}
		if (existing == source) {
			// registered ahead of its turn by a reference of an earlier root (issue #311)
			return null;
		}
		if (existing instanceof EObject existingEO) {
			copyStateInto(source, original, existingEO, server, em);
			return existingEO;
		}
		// a new root: a list target reached from it that refers back finds this instance (#381)
		aheadOfTurn.put(original, source);
		sanitizeNonContainmentReferences(source, original, server, em);
		adoptExistingContainmentChildren(source, server, em);
		em.persist(source);
		return null;
	}

	/**
	 * Replaces containment children whose row <em>already exists</em> with their managed
	 * instances, so the cascade updates them instead of inserting them again (issue #130).
	 * <p>
	 * The existence check used to cover the resource root only. That is enough while a child
	 * reaches the database exclusively through its parent — but a cross-document containment
	 * child is also a root of its own resource, so saving that resource first writes the row,
	 * and the parent's save then cascaded an unconditional INSERT into a primary-key violation.
	 * Which of the two resources was saved first therefore decided whether the save worked at
	 * all, and save order must be transparent to the caller.
	 * <p>
	 * Recursive, because the child may own children of its own, and applied to both arities.
	 * A child without a usable id is left alone: it is genuinely new, and the cascade inserting
	 * it is correct.
	 */
	@SuppressWarnings("unchecked")
	private void adoptExistingContainmentChildren(EObject source, Server server, EntityManager em) {
		if (isNull(server)) {
			return;
		}
		for (EReference ref : source.eClass().getEAllReferences()) {
			if (!ref.isContainment() || !ref.isChangeable() || !EMFHelper.isPersisted(ref)) {
				continue;
			}
			if (ref.isMany()) {
				List<EObject> children = (List<EObject>) source.eGet(ref);
				for (int index = 0; index < children.size(); index++) {
					EObject adopted = adoptChild(children.get(index), source, ref, server, em);
					if (nonNull(adopted)) {
						children.set(index, adopted);
					}
				}
			} else {
				Object child = ((InternalEObject) source).eGet(ref, false);
				if (child instanceof EObject childEO) {
					EObject adopted = adoptChild(childEO, source, ref, server, em);
					if (nonNull(adopted)) {
						source.eSet(ref, adopted);
					}
				}
			}
		}
	}

	/**
	 * Returns the managed instance carrying this child's state when its row already exists,
	 * or {@code null} when the child should stay as it is. Recurses either way, so ownership
	 * deeper in the tree is adopted too.
	 */
	private EObject adoptChild(EObject child, EObject owner, EReference reference, Server server, EntityManager em) {
		if (isNull(child) || child.eIsProxy()) {
			return null;
		}
		ClassDescriptor descriptor = server.getDescriptorForAlias(child.eClass().getName());
		if (isNull(descriptor)) {
			return null;
		}
		Object childId = findKey(child);
		if (isNull(childId) || (!(childId instanceof Object[]) && isDefaultIdValue(childId))) {
			adoptExistingContainmentChildren(child, server, em);
			return null;
		}
		Object existing = em.find(descriptor.getJavaClass(), childId);
		if (!(existing instanceof EObject managed)) {
			adoptExistingContainmentChildren(child, server, em);
			return null;
		}
		refuseTakeover(child, managed, owner, reference, em);
		// the row is there: update the managed instance rather than hand the cascade a twin
		copyStateInto(child, managed, server, em);
		return managed;
	}

	/**
	 * Refuses to adopt a child that another owner still holds (issue #440).
	 * <p>
	 * Adopting a child whose row exists is how a move is stored (issues #332, #333): the row
	 * changes its owner. The same happened to a <em>different</em> object that only shares the
	 * id — ids unique below their container are valid EMF — and the owner in the store lost its
	 * child without a word. The two differ in what the caller holds: in a move the former owner
	 * is loaded and has let the child go; here it still holds a child with that id, or was
	 * never loaded, so nothing says it lets go. Then the save is refused, naming the id and both
	 * owners, before the row changes hands.
	 * <p>
	 * Asked of the store without a flush: an owner this save has already taken the child from
	 * still owns it there, and is found released in memory.
	 */
	private void refuseTakeover(EObject child, EObject managedChild, EObject owner, EReference reference,
			EntityManager em) {
		if (isNull(owner) || isNull(reference)) {
			return;
		}
		String ownerAlias = reference.getEContainingClass().getName();
		List<?> storedOwners;
		try {
			storedOwners = em.createQuery("SELECT o FROM " + ownerAlias + " o WHERE "
					+ (reference.isMany() ? ":child MEMBER OF o." + reference.getName()
							: "o." + reference.getName() + " = :child"))
					.setParameter("child", managedChild)
					.setFlushMode(FlushModeType.COMMIT)
					.getResultList();
		} catch (IllegalArgumentException e) {
			// a mapping the query language cannot navigate: nothing to ask the store by
			LOG.log(Level.FINE, e, () -> "Could not look up the stored owner of " + describe(child));
			return;
		}
		String ownerKey = matchKey(owner);
		for (Object stored : storedOwners) {
			if (!(stored instanceof EObject storedOwner)) {
				continue;
			}
			String storedKey = matchKey(storedOwner);
			if (isNull(storedKey) || (storedKey.equals(ownerKey)
					&& hierarchyRoot(storedOwner.eClass()) == hierarchyRoot(owner.eClass()))) {
				continue;
			}
			EObject loaded = findLoaded(storedOwner);
			if (nonNull(loaded) && !holds(loaded, reference, child)) {
				// the caller took it out of there: a move
				continue;
			}
			throw new IllegalStateException("Save refused: " + describe(child) + " in " + describe(owner) + "."
					+ reference.getName() + " is already stored as a child of " + describe(storedOwner)
					+ (isNull(loaded)
							? ", which is not loaded and so has not released it"
							: ", which still holds a child with that id")
					+ " — saving would silently take it from there. A different object needs an id of its own;"
					+ " to move the stored one, remove it from " + describe(storedOwner) + " first");
		}
	}

	/** The caller's object with the identity of the given stored one, in this resource or a loaded one of its set. */
	private EObject findLoaded(EObject stored) {
		String key = matchKey(stored);
		EClass root = hierarchyRoot(stored.eClass());
		List<Resource> resources = new ArrayList<>();
		resources.add(this);
		if (nonNull(getResourceSet())) {
			getResourceSet().getResources().stream().filter(r -> r != this && r.isLoaded()).forEach(resources::add);
		}
		for (Resource resource : resources) {
			// never populate a resource for the question: what is not loaded is not held
			List<EObject> roots = resource instanceof JPAResourceImpl jpa ? jpa.writableContents()
					: resource.getContents();
			for (EObject rootObject : new ArrayList<>(roots)) {
				if (matches(rootObject, root, key)) {
					return rootObject;
				}
				for (Iterator<EObject> contents = rootObject.eAllContents(); contents.hasNext();) {
					EObject candidate = contents.next();
					if (matches(candidate, root, key)) {
						return candidate;
					}
				}
			}
		}
		return null;
	}

	private static boolean matches(EObject candidate, EClass root, String key) {
		return hierarchyRoot(candidate.eClass()) == root && key.equals(matchKey(candidate));
	}

	/** Whether the owner holds, in the given containment, a child with the id of the given one. */
	private static boolean holds(EObject owner, EReference reference, EObject child) {
		if (!reference.getEContainingClass().isSuperTypeOf(owner.eClass())) {
			return false;
		}
		String key = matchKey(child);
		Object value = ((InternalEObject) owner).eGet(reference, false);
		Collection<?> held = value instanceof Collection<?> many ? many : isNull(value) ? List.of() : List.of(value);
		return held.stream().anyMatch(h -> h instanceof EObject held0 && Objects.equals(key, matchKey(held0)));
	}

	private static String describe(EObject object) {
		return object.eClass().getName() + " '" + matchKey(object) + "'";
	}

	/**
	 * Replaces non-containment reference values that are plain (unmanaged) EObjects with
	 * JPA-managed handles via {@code em.getReference} before persisting. Without this,
	 * commit's cascade-persist scan encounters unmanaged {@code DynamicEObjectImpl}s
	 * ("not a known Entity type") and foreign keys of new entities are not written.
	 * <p>
	 * Single-valued bidirectional references are additionally recovered from the
	 * {@code original} object: the standard EMF copier ({@code toManagedEntity}) omits
	 * bidirectional references whose target is not part of the copied tree.
	 * Values without a usable id are left alone.
	 */
	@SuppressWarnings("unchecked")
	private void sanitizeNonContainmentReferences(EObject source, EObject original, Server server,
			EntityManager em) {
		if (isNull(server)) {
			return;
		}
		for (EReference ref : source.eClass().getEAllReferences()) {
			if (!ref.isChangeable() || !EMFHelper.isPersisted(ref) || ref.isContainment()) {
				continue;
			}
			ClassDescriptor refDescriptor = server.getDescriptorForAlias(ref.getEReferenceType().getName());
			if (isNull(refDescriptor)) {
				continue;
			}
			if (ref.isMany()) {
				List<EObject> values = (List<EObject>) source.eGet(ref);
				if (values.isEmpty() && nonNull(ref.getEOpposite()) && nonNull(original) && original != source
						&& original.eClass() == source.eClass()) {
					// Recover the elements the EMF copier dropped for a bidirectional many-valued
					// reference — its targets lie outside the copied tree, like the single-valued
					// case below (#335: the links of a new object's n:m were never written)
					for (EObject element : (List<EObject>) original.eGet(ref)) {
						EObject handle = managedHandle(element, refDescriptor, server, em);
						if (isNull(handle) && !isEntityInstance(server, element)) {
							// a plain target without a row, saved later in the same saveAll: dropped
							// here, the link was lost for good (issue #409)
							handle = entityAheadOfTurn(element, server, em);
						}
						if (nonNull(handle)) {
							values.add(handle);
						} else if (isEntityInstance(server, element)) {
							values.add(element);
						}
					}
				}
				for (int i = 0; i < values.size(); i++) {
					EObject managed = managedHandle(values.get(i), refDescriptor, server, em);
					if (isNull(managed)) {
						managed = entityAheadOfTurn(values.get(i), server, em);
					}
					if (nonNull(managed) && managed != values.get(i)) {
						EObject previous = values.set(i, managed);
						if (source == original) {
							int index = i;
							callerReferences.add(() -> values.set(index, previous));
						}
					}
				}
			} else {
				Object value = ((InternalEObject) source).eGet(ref, false);
				boolean recovered = false;
				if (isNull(value) && nonNull(ref.getEOpposite()) && nonNull(original) && original != source
						&& original.eClass() == source.eClass()) {
					// Recover the value the EMF copier dropped for bidirectional refs.
					value = ((InternalEObject) original).eGet(ref, false);
					recovered = nonNull(value);
				}
				if (value instanceof EObject eo) {
					EObject managed = managedHandle(eo, refDescriptor, server, em);
					if (isNull(managed)) {
						// a plain target without a row, saved in the same call (issue #406): handed
						// to the cascade as it is, EclipseLink refuses it as no known entity, and a
						// many-to-one has no cascade at all — so it is converted here and registered
						// once the object is sanitized (see upsert), and its own save then finds
						// the row, as for a list target (#381)
						managed = entityAheadOfTurn(eo, server, em);
						if (nonNull(managed)) {
							pendingPersist.add(managed);
						}
					}
					if (nonNull(managed) && (recovered || managed != eo)) {
						source.eSet(ref, managed);
						if (source == original) {
							callerReferences.add(() -> source.eSet(ref, eo));
						}
					}
				}
			}
		}
	}

	/**
	 * The {@code em.find}/{@code em.getReference} key of an object: the scalar id value,
	 * or an {@code Object[]} in id-attribute (= PK-field) order for composite-id types
	 * (issue #109); {@code null} when any component is unset.
	 */
	private static Object findKey(EObject source) {
		List<EAttribute> ids = CompositeIds.idAttributes(source.eClass());
		if (ids.isEmpty()) {
			return null;
		}
		if (ids.size() == 1) {
			return source.eGet(ids.get(0));
		}
		Object[] key = new Object[ids.size()];
		for (int i = 0; i < ids.size(); i++) {
			key[i] = source.eGet(ids.get(i));
			if (isNull(key[i])) {
				return null;
			}
		}
		return key;
	}

	/**
	 * Returns a JPA-managed handle for a value this entity manager does not manage — a plain
	 * EObject or a detached instance of the entity class — with a persisted id, or {@code null}
	 * when the value is already managed, carries no usable id or has no row yet.
	 */
	private EObject managedHandle(EObject value, ClassDescriptor refDescriptor, Server server,
			EntityManager em) {
		if (isNull(value) || value.eIsProxy()) {
			return null;
		}
		if (isEntityInstance(server, value) && em.contains(value)) {
			// managed by this entity manager already: the reference is written as it is
			return null;
		}
		// a plain object, or an instance of the entity class this entity manager does not
		// manage — typically a row resolved through getEObject: handed to the persist cascade
		// as it is, it would be inserted again (#331); a target that does not exist yet has no
		// reference, and the cascade inserting it stays correct
		EObject handle = referenceHandle(value, refDescriptor, em);
		if (nonNull(handle) || isNull(server.getDescriptor(value.getClass()))) {
			return handle;
		}
		if (!isEntityInstance(server, value)) {
			// an entity class carrying another EClass — EMF instantiates a dynamic subtype of a
			// generated class as the generated implementation (issue #311): converted to its
			// own entity class, or the cascade would file it under the implementation's type
			return toEntity(value, server);
		}
		// a new instance of the entity class itself, with an id and no row yet — an object of
		// another resource that is saved later, or a later root of this one. A plain object in
		// that position is written as its id and inserted by its own save; an entity instance
		// EclipseLink discovers at commit and refuses as unregistered, so it is registered here,
		// and its own save then finds the row (issue #311)
		if (aheadOfTurn.containsKey(value)) {
			// on its way already — a cycle back to an object registered further up
			return value;
		}
		aheadOfTurn.put(value, value);
		// its own references first: what it reaches is not seen by sanitizing otherwise, and a
		// new object behind a many-to-one, which has no cascade, stays unregistered (issue #406)
		sanitizeNonContainmentReferences(value, value, server, em);
		// registered once the root is through, not here (issue #409): persisted now, its cascade
		// reaches back into objects still being sanitized — a Location's Things to the Thing, its
		// Datastreams to a Datastream — registers them as they are, and what hangs behind their
		// many-to-ones stays unregistered, while the registered object is never sanitized again
		pendingPersist.add(value);
		return value;
	}

	/**
	 * The entity instance standing for a plain list target that has no row yet (issue #381).
	 * <p>
	 * A single-valued reference to such an object is written as its id, and the object is
	 * inserted by its own save. A list goes through its join table, and the persist cascade
	 * hands every element to EclipseLink, which refuses a plain object as no known entity — so
	 * the target is converted to its entity class here and inserted along with the object that
	 * lists it. Its own save, later in this one or in another resource, then finds the row and
	 * updates it, as for the entity instances of issue #311.
	 * <p>
	 * The conversion is remembered for the save: a target listed twice, or a cycle back to a
	 * new root, reuses the instance instead of producing a second one with the same key.
	 *
	 * @return the entity instance, or {@code null} for a proxy, an entity instance, an object
	 *         without a usable id or of a type without a descriptor — those stay as they are
	 */
	private EObject entityAheadOfTurn(EObject value, Server server, EntityManager em) {
		if (isNull(value) || value.eIsProxy()) {
			return null;
		}
		EObject known = aheadOfTurn.get(value);
		if (nonNull(known)) {
			return known;
		}
		if (isEntityInstance(server, value) || isNull(server.getDescriptorForAlias(value.eClass().getName()))) {
			return null;
		}
		Object id = findKey(value);
		if (isNull(id) || (!(id instanceof Object[]) && isDefaultIdValue(id))) {
			return null;
		}
		EObject entity = toEntity(value, server);
		aheadOfTurn.put(value, entity);
		sanitizeNonContainmentReferences(entity, value, server, em);
		adoptExistingContainmentChildren(entity, server, em);
		return entity;
	}

	/**
	 * Returns the {@code em.getReference} handle of an object with a persisted id, whatever its
	 * class, or {@code null} for a proxy or an object without a usable id.
	 */
	private static EObject referenceHandle(EObject value, ClassDescriptor refDescriptor, EntityManager em) {
		if (value.eIsProxy()) {
			return null;
		}
		Object id = findKey(value);
		if (isNull(id) || (!(id instanceof Object[]) && isDefaultIdValue(id))) {
			return null;
		}
		// em.find, not em.getReference: for a row that does not exist yet getReference throws,
		// and JPA marks the transaction rollback-only even when the exception is caught — a
		// target saved later in the same save (a self reference, both sides new) must not doom it
		try {
			Object managed = em.find(refDescriptor.getJavaClass(), id);
			return managed instanceof EObject managedEO ? managedEO : null;
		} catch (RuntimeException e) {
			LOG.log(Level.FINE, "em.find failed while sanitizing reference to "
					+ value.eClass().getName(), e);
			return null;
		}
	}

	/**
	 * Mirrors generated ids back onto the caller's EObjects: when a plain EMF object was
	 * converted to a managed entity for saving ({@code toManagedEntity}), a sequence-
	 * generated id lands only on the managed copy — the resource contract (parity with
	 * the Mongo backend) is that the saved EObject carries its id after {@code save}.
	 */
	private static void writeBackGeneratedIds(List<EObject[]> managedPairs) {
		for (EObject[] pair : managedPairs) {
			EObject original = pair[0];
			EObject managed = pair[1];
			EAttribute idAttr = original.eClass().getEIDAttribute();
			if (isNull(idAttr)) {
				continue;
			}
			Object originalId = original.eGet(idAttr);
			Object managedId = managed.eGet(idAttr);
			if ((isNull(originalId) || isDefaultIdValue(originalId))
					&& nonNull(managedId) && !isDefaultIdValue(managedId)) {
				original.eSet(idAttr, managedId);
			}
		}
	}

	private static boolean isDefaultIdValue(Object id) {
		if (id instanceof Number n) {
			return n.longValue() == 0L;
		}
		if (id instanceof String s) {
			return s.isEmpty();
		}
		return false;
	}

	/**
	 * Mirrors attribute values and containment references from {@code source} onto
	 * {@code target}. Non-containment singular references are updated via
	 * {@link EntityManager#getReference(Class, Object)} so that {@code target} ends up
	 * with a JPA-managed reference (hollow proxy) — never a detached {@link EObject}
	 * that commit's cascade-register-new scan would try to INSERT.
	 * <p>
	 * A non-containment ref is only rewritten when the id pointed to by {@code source}
	 * differs from the id currently held by {@code target}; otherwise the existing
	 * managed state is left alone, avoiding spurious dirty-tracking.
	 */
	private void copyStateInto(EObject source, EObject target, Server server, EntityManager em) {
		copyStateInto(source, null, target, server, em);
	}

	/**
	 * As {@link #copyStateInto(EObject, EObject, Server, EntityManager)}, with the caller's
	 * object the source was copied from: a single-valued bidirectional reference the copier
	 * dropped is taken from there, so the update does not clear a foreign key the save of
	 * another type has written ahead of this one in the same saveAll (issue #406).
	 */
	private void copyStateInto(EObject source, EObject original, EObject target, Server server,
			EntityManager em) {
		for (EAttribute attr : source.eClass().getEAllAttributes()) {
			// the persisted form (issue #363): a derived or volatile attribute that is not transient is
			// mapped, so an update must carry it as well
			if (!attr.isChangeable() || !EMFHelper.isPersisted(attr)) {
				continue;
			}
			if (attr.isUnsettable() && !source.eIsSet(attr)) {
				// unset is a state of its own (issue #404), not the default eGet answers for it
				if (target.eIsSet(attr)) {
					target.eUnset(attr);
				}
				continue;
			}
			Object srcValue = source.eGet(attr);
			Object tgtValue = target.eGet(attr);
			// a set default over an unset target is a change, though eGet answers the same for both
			if (!Objects.equals(srcValue, tgtValue) || (attr.isUnsettable() && !target.eIsSet(attr))) {
				target.eSet(attr, srcValue);
			}
		}
		for (EReference ref : source.eClass().getEAllReferences()) {
			if (!ref.isChangeable() || !EMFHelper.isPersisted(ref)) {
				continue;
			}
			if (ref.isContainment() && nonNull(server) && isContainedObject(server, target, ref)) {
				// an encoded child (issue #363) has no identity to be matched by: the source's
				// value replaces it as a whole, as copies — the source keeps its own children
				Object srcValue = ((InternalEObject) source).eGet(ref, false);
				if (srcValue instanceof Collection<?> children) {
					target.eSet(ref, EcoreUtil.copyAll(children));
				} else {
					target.eSet(ref, srcValue instanceof EObject child ? EcoreUtil.copy(child) : null);
				}
				continue;
			}
			if (ref.isMany()) {
				if (ref.isContainment()) {
					syncContainmentList(source, target, ref, server, em);
				} else {
					syncReferenceList(droppedOppositeList(source, original, ref) ? original : source, target,
							ref, server, em);
				}
				continue;
			}
			Object srcValue = ((InternalEObject) source).eGet(ref, false);
			if (ref.isContainment()) {
				// Same-id child: update the MANAGED instance in place rather than eSet the
				// source's fresh copy over it — the copy is unregistered, and EclipseLink
				// would treat the swap as remove-plus-add (INSERT of a row that exists).
				Object current = ((InternalEObject) target).eGet(ref, false);
				if (srcValue instanceof EObject srcChild && current instanceof EObject managedChild
						&& Objects.equals(CompositeIds.fragment(srcChild), CompositeIds.fragment(managedChild))) {
					copyStateInto(srcChild, managedChild, server, em);
				} else {
					target.eSet(ref, srcValue instanceof EObject newChild ? prepareChild(newChild, source, ref, server, em) : srcValue);
				}
				continue;
			}
			if (isNull(srcValue)) {
				srcValue = droppedOpposite(source, original, ref, server, em);
			}
			// Non-containment singular ref: use em.getReference to avoid handing a
			// detached/proxy EObject to EclipseLink's cascade-register-new.
			copyNonContainmentRef(target, ref, srcValue, server, em);
		}
	}

	/**
	 * Brings a many-valued containment collection of the managed entity in line with the
	 * source (issue #143). This used to be skipped entirely ("collections handled by
	 * EclipseLink's IndirectList"), which only holds when the managed collection is
	 * mutated — and nothing mutated it, so no addition and no removal on an
	 * already-persisted parent ever reached the unit of work.
	 * <p>
	 * Matching runs by id, never by position: an existing child must stay as its
	 * <em>managed</em> instance — adding the source's fresh copy instead would make
	 * EclipseLink INSERT a row that already exists (change comparison keys on instance
	 * identity, {@code ContainerPolicy.compareCollectionsForChange} uses an
	 * {@code IdentityHashMap}). Matched children have their state copied recursively;
	 * source-only children are added and cascade-persisted; children the source no longer
	 * has are removed from the list, which is what makes them unreachable for the
	 * private-owned discovery (#142) that turns dropped containment into DELETEs.
	 */
	@SuppressWarnings("unchecked")
	private void syncContainmentList(EObject source, EObject target, EReference ref,
			Server server, EntityManager em) {
		List<EObject> sourceChildren = (List<EObject>) source.eGet(ref);
		List<EObject> targetChildren = (List<EObject>) target.eGet(ref);

		Map<String, EObject> managedByKey = new LinkedHashMap<>();
		for (EObject child : targetChildren) {
			String key = matchKey(child);
			if (nonNull(key)) {
				managedByKey.put(key, child);
			}
		}
		List<EObject> toAdd = new ArrayList<>();
		List<EObject> desired = new ArrayList<>();
		for (EObject child : sourceChildren) {
			String key = matchKey(child);
			EObject managed = nonNull(key) ? managedByKey.remove(key) : null;
			if (nonNull(managed)) {
				copyStateInto(child, managed, server, em);
				desired.add(managed);
			} else {
				EObject prepared = prepareChild(child, source, ref, server, em);
				toAdd.add(prepared);
				desired.add(prepared);
			}
		}
		// whatever is left is an orphan; dropping it from the managed list is the signal
		targetChildren.removeAll(managedByKey.values());
		targetChildren.addAll(toAdd);
		// the source's order is the stored order (issue #330): move, never remove and re-add,
		// so no child looks dropped to the orphan removal
		if (targetChildren instanceof EList<EObject> list && !list.equals(desired)) {
			for (int index = 0; index < desired.size(); index++) {
				int current = list.indexOf(desired.get(index));
				if (current >= 0 && current != index) {
					list.move(index, current);
				}
			}
		}
	}

	/**
	 * What a stored child is matched by: its id, or — for a class without an id attribute — the
	 * synthetic key it was loaded with (issue #403). A child that has neither is new.
	 */
	private static String matchKey(EObject child) {
		String fragment = CompositeIds.fragment(child);
		return nonNull(fragment) ? fragment : ESyntheticKeyAccessor.keyOf(child);
	}

	/**
	 * Prepares a containment child the managed owner does not hold yet (issues #332, #333):
	 * a child whose row exists — moved from another owner — becomes its managed instance, so
	 * it is re-parented instead of inserted again; a plain {@code EObject} is converted to an
	 * instance of its entity class, which EclipseLink needs to persist it at all; either way its
	 * references and deeper children are prepared like on the insert path.
	 */
	private EObject prepareChild(EObject child, EObject owner, EReference reference, Server server, EntityManager em) {
		if (isNull(server) || child.eIsProxy()) {
			return child;
		}
		EObject adopted = adoptChild(child, owner, reference, server, em);
		if (nonNull(adopted)) {
			return adopted;
		}
		EObject entity = isEntityInstance(server, child) ? child : toEntity(child, server);
		sanitizeNonContainmentReferences(entity, child, server, em);
		adoptExistingContainmentChildren(entity, server, em);
		return entity;
	}

	/**
	 * Converts a plain {@code EObject} tree into instances of the entity classes, copying all
	 * features — the insert path's {@code toManagedEntity}, usable from the update path.
	 * Returns the source when its type has no descriptor.
	 */
	private static EObject toEntity(EObject source, Server server) {
		ClassDescriptor descriptor = server.getDescriptorForAlias(source.eClass().getName());
		if (isNull(descriptor)) {
			return source;
		}
		EObject target = EDynamicHelper.createInstance(descriptor);
		ECopier copier = new ECopier(target, null);
		copier.setCopyContainments(true);
		copier.setCopyFunction(entityFactory(server));
		EObject result = copier.copy(source);
		copier.copyReferences();
		return result;
	}

	/**
	 * Brings a many-valued non-containment reference of the managed entity in line with the
	 * source (issue #336). Matching runs by id — a proxy's by its URI fragment, so it is not
	 * resolved; an unchanged set of targets leaves the managed list untouched. Removed targets
	 * leave the list (their rows stay), added ones join it as managed instances.
	 */
	@SuppressWarnings("unchecked")
	private void syncReferenceList(EObject source, EObject target, EReference ref,
			Server server, EntityManager em) {
		ClassDescriptor refDescriptor = nonNull(server)
				? server.getDescriptorForAlias(ref.getEReferenceType().getName())
				: null;
		if (isNull(refDescriptor)) {
			return;
		}
		Object raw = source.eGet(ref, false);
		List<EObject> sourceElements = raw instanceof InternalEList<?> internal
				? (List<EObject>) internal.basicList()
				: (List<EObject>) raw;
		Map<String, EObject> sourceByKey = new LinkedHashMap<>();
		for (EObject element : sourceElements) {
			String key = element.eIsProxy() ? proxyKey(element) : CompositeIds.fragment(element);
			if (isNull(key)) {
				// an element without an identity cannot be matched — leave the managed list alone
				return;
			}
			sourceByKey.put(key, element);
		}
		List<EObject> targetElements = (List<EObject>) target.eGet(ref);
		Set<String> targetKeys = new LinkedHashSet<>();
		for (EObject element : targetElements) {
			targetKeys.add(CompositeIds.fragment(element));
		}
		if (targetKeys.equals(sourceByKey.keySet())) {
			return;
		}
		targetElements.removeIf(element -> !sourceByKey.containsKey(CompositeIds.fragment(element)));
		for (Map.Entry<String, EObject> entry : sourceByKey.entrySet()) {
			if (targetKeys.contains(entry.getKey())) {
				continue;
			}
			EObject element = entry.getValue();
			Object id = element.eIsProxy() ? convertId(entry.getKey(), refDescriptor) : findKey(element);
			Object managed = isNull(id) ? null : em.find(refDescriptor.getJavaClass(), id);
			if (managed instanceof EObject managedElement) {
				targetElements.add(managedElement);
			} else {
				// a target without a row: it used to be dropped here, link and all (#381). An
				// instance of its entity class is inserted as it is, like on the insert path (#311)
				EObject ahead = isEntityInstance(server, element) && !element.eIsProxy() && nonNull(id)
						? element
						: entityAheadOfTurn(element, server, em);
				if (nonNull(ahead)) {
					targetElements.add(ahead);
					if (!em.contains(ahead)) {
						em.persist(ahead);
					}
				}
			}
		}
	}

	/**
	 * The id a lazy proxy carries: its URI fragment, or the id segment of the
	 * {@code //refName/idAttrName/idValue} form the indirection policy writes.
	 */
	private static String proxyKey(EObject proxy) {
		String fragment = EcoreUtil.getURI(proxy).fragment();
		if (nonNull(fragment) && fragment.startsWith("//")) {
			String[] parts = fragment.substring(2).split("/");
			return parts.length >= 3 ? parts[2] : null;
		}
		return fragment;
	}

	/**
	 * Whether the EMF copier dropped the elements of a many-valued bidirectional reference: empty
	 * on the copy, filled on the caller's object. The update then syncs from the caller's object,
	 * or a link written ahead of its turn earlier in the same saveAll is removed (issue #409). A
	 * list the caller really emptied is empty on both.
	 */
	@SuppressWarnings("unchecked")
	private static boolean droppedOppositeList(EObject source, EObject original, EReference ref) {
		return nonNull(original) && original != source && original.eClass() == source.eClass()
				&& nonNull(ref.getEOpposite()) && ((List<EObject>) source.eGet(ref)).isEmpty()
				&& !((List<EObject>) original.eGet(ref)).isEmpty();
	}

	/**
	 * The value of a single-valued bidirectional reference the EMF copier dropped because its
	 * target lies outside the copied tree, as the managed instance of its row — or {@code null}
	 * when there is no such value or the target has no row yet. Only an existing row is taken:
	 * a target saved later finds and links this object from its own side.
	 */
	private static EObject droppedOpposite(EObject source, EObject original, EReference ref, Server server,
			EntityManager em) {
		if (isNull(original) || original == source || original.eClass() != source.eClass()
				|| isNull(ref.getEOpposite()) || isNull(server)) {
			return null;
		}
		Object value = ((InternalEObject) original).eGet(ref, false);
		ClassDescriptor refDescriptor = server.getDescriptorForAlias(ref.getEReferenceType().getName());
		if (!(value instanceof EObject target) || isNull(refDescriptor)) {
			return null;
		}
		return referenceHandle(target, refDescriptor, em);
	}

	private static void copyNonContainmentRef(EObject target, EReference ref, Object srcValue,
			Server server, EntityManager em) {
		EAttribute refIdAttr = ref.getEReferenceType().getEIDAttribute();
		if (isNull(refIdAttr)) {
			target.eSet(ref, srcValue);
			return;
		}
		Object srcRefId = srcValue instanceof EObject eo ? eo.eGet(refIdAttr) : null;
		if (isNull(srcRefId)) {
			target.eSet(ref, null);
			return;
		}
		// Always route through em.getReference so the attribute slot holds a
		// JPA-managed reference — never a detached or lazy-proxy EObject that
		// commit's cascade-register-new scan would mistake for a new entity.
		ClassDescriptor refDesc = nonNull(server)
				? server.getDescriptorForAlias(ref.getEReferenceType().getName())
				: null;
		if (isNull(refDesc)) {
			target.eSet(ref, srcValue instanceof EObject eo ? eo : null);
			return;
		}
		try {
			Object managed = em.getReference(refDesc.getJavaClass(), srcRefId);
			if (managed instanceof EObject managedEO) {
				target.eSet(ref, managedEO);
			}
		} catch (RuntimeException e) {
			LOG.log(Level.FINE, "em.getReference failed for ref " + ref.getName(), e);
		}
	}

	private void applyCacheNewObjectsOption(EntityManager em, Map<?, ?> options) {
		Boolean cacheNew = Options.getCacheNewObjects(options);
		if (isNull(cacheNew)) {
			return;
		}
		try {
			UnitOfWork uow = em.unwrap(UnitOfWork.class);
			if (nonNull(uow)) {
				uow.setShouldNewObjectsBeCached(cacheNew);
			}
		} catch (RuntimeException e) {
			LOG.log(Level.FINE, "Unable to unwrap UnitOfWork to apply cache-new-objects option", e);
		}
	}

	@Override
	public void delete(Map<?, ?> options) throws IOException {
		getErrors().clear();
		getWarnings().clear();
		boolean clearReferences = clearReferences(options);
		try (Lease lease = leaseChecked(); EntityManager em = lease.createEntityManager()) {
			Server server = serverOf(lease);
			EList<EObject> contents = writableContents();
			if (clearReferences) {
				// the one check that can still refuse, before the transaction and anything in it
				refuseRequiredReferences(em, server, contents);
			}
			em.getTransaction().begin();
			try {
				Set<ClassDescriptor> cleared = clearReferences
						? clearInboundReferences(em, server, contents, Options.getWriteChunkSize(options))
						: Set.of();
				List<EObject> opposites = new ArrayList<>();
				List<EObject> removed = new ArrayList<>();
				List<String> missing = new ArrayList<>();
				// a copy: removing an object with a bidirectional reference updates
				// its opposite, which can touch this list while it is iterated
				for (EObject eo : new ArrayList<>(contents)) {
					Object managed = managedForDelete(em, server, eo);
					if (isNull(managed)) {
						missing.add(eo.eClass().getName() + " " + describeKey(findKey(eo)));
						continue;
					}
					if (managed instanceof EObject managedEO) {
						detachFromOpposites(managedEO, opposites);
					}
					em.remove(managed);
					removed.add(eo);
				}
				if (!missing.isEmpty() && Options.isDeleteRequireExisting(options)) {
					throw new DeleteRefusal(PersistenceDiagnostic.CODE_NOT_FOUND,
							"Nothing to delete for " + String.join(", ", missing) + ": no row with this id");
				}
				// a DELETE the store suppresses affects no row and raises no error, and without a
				// version attribute EclipseLink does not look at the row count (issue #371)
				em.flush();
				List<String> kept = stillStored(em, server, removed, Options.getWriteChunkSize(options));
				if (!kept.isEmpty()) {
					throw new DeleteRefusal(PersistenceDiagnostic.CODE_DELETE_REFUSED,
							"The store kept " + String.join(", ", kept)
									+ " — a row level security policy or a trigger suppressed the delete");
				}
				em.getTransaction().commit();
				missing.forEach(object -> getWarnings().add(PersistenceDiagnostic.warning(
						PersistenceDiagnostic.CODE_NOT_FOUND, DIAGNOSTIC_SOURCE,
						"Nothing to delete for " + object + ": no row with this id", getURI())));
				evictFromSharedCache(em, opposites);
				evictCleared(server, cleared);
				contents.clear();
			} catch (RuntimeException e) {
				if (em.getTransaction().isActive()) {
					em.getTransaction().rollback();
				}
				if (e instanceof DeleteRefusal refusal) {
					// the refusal says what was refused; nothing about it is a failure of the store
					getErrors().add(PersistenceDiagnostic.error(refusal.code, DIAGNOSTIC_SOURCE, refusal.getMessage(),
							getURI(), null));
					throw new IOException(refusal.getMessage());
				}
				getErrors().add(PersistenceDiagnostic.error(refusalCode(e), DIAGNOSTIC_SOURCE,
						"Failed to delete resource: " + e.getMessage(), getURI(), e));
				throw new IOException("Failed to delete resource: " + getURI(), e);
			}
		}
	}

	/**
	 * The managed instance {@code delete} removes for an object of its contents, or
	 * {@code null} when there is no row to remove. Looked up by key rather than merged
	 * (issue #369): a merge registers an object the persistence context does not know as new,
	 * and the remove of a new object only unregisters it — no {@code DELETE} is issued. With
	 * the shared cache off that is every object a reader hands out.
	 */
	private static Object managedForDelete(EntityManager em, Server server, EObject eo) {
		ClassDescriptor descriptor = nonNull(server)
				? server.getDescriptorForAlias(eo.eClass().getName())
				: null;
		if (isNull(descriptor)) {
			return em.merge(eo);
		}
		Object key = findKey(eo);
		if (isNull(key) || (!(key instanceof Object[]) && isDefaultIdValue(key))) {
			return null;
		}
		return em.find(descriptor.getJavaClass(), key);
	}

	/**
	 * The objects among the removed ones whose row is still there after the flush, described
	 * for the message (issue #371). Asked with a scalar query per type — the ids, never the
	 * entities, so nothing is built from a row the persistence context already removed. A type
	 * without an id attribute cannot be asked and is left out.
	 */
	private static List<String> stillStored(EntityManager em, Server server, List<EObject> removed, int chunkSize) {
		List<String> kept = new ArrayList<>();
		if (isNull(server)) {
			return kept;
		}
		Map<EClass, List<Object>> keysByType = new LinkedHashMap<>();
		for (EObject eo : removed) {
			Object key = findKey(eo);
			if (nonNull(key) && nonNull(server.getDescriptorForAlias(eo.eClass().getName()))) {
				keysByType.computeIfAbsent(eo.eClass(), type -> new ArrayList<>()).add(key);
			}
		}
		keysByType.forEach((type, keys) -> {
			String alias = server.getDescriptorForAlias(type.getName()).getAlias();
			List<EAttribute> ids = CompositeIds.idAttributes(type);
			if (ids.size() == 1) {
				String id = ids.get(0).getName();
				for (List<Object> batch : chunked(keys, chunkSize)) {
					for (Object found : em.createQuery("SELECT e." + id + " FROM " + alias + " e WHERE e." + id
							+ " IN :ids").setParameter("ids", batch).getResultList()) {
						kept.add(type.getName() + " " + describeKey(found));
					}
				}
				return;
			}
			StringBuilder where = new StringBuilder();
			for (int i = 0; i < ids.size(); i++) {
				where.append(i == 0 ? " WHERE " : " AND ").append("e.").append(ids.get(i).getName()).append(" = :k")
						.append(i);
			}
			for (Object key : keys) {
				TypedQuery<Long> count = em.createQuery("SELECT COUNT(e) FROM " + alias + " e" + where, Long.class);
				Object[] components = (Object[]) key;
				for (int i = 0; i < components.length; i++) {
					count.setParameter("k" + i, components[i]);
				}
				if (count.getSingleResult() > 0) {
					kept.add(type.getName() + " " + describeKey(key));
				}
			}
		});
		return kept;
	}

	private static String describeKey(Object key) {
		if (isNull(key)) {
			return "without an id";
		}
		return "'" + (key instanceof Object[] parts ? Arrays.toString(parts) : key) + "'";
	}

	/**
	 * Whether the delete clears the references to the deleted objects first
	 * ({@link Options#OPTION_DELETE_CLEAR_REFERENCES}, issue #347). Ignoring them is refused: the
	 * database's foreign keys forbid a dangling reference, so this backend does not declare
	 * {@code StoreFeature.DELETE_IGNORE_REFERENCES}.
	 */
	private boolean clearReferences(Map<?, ?> options) throws IOException {
		if (Options.isDeleteIgnoreReferences(options)) {
			String message = "Delete refused: " + Options.OPTION_DELETE_IGNORE_REFERENCES
					+ " is not served here — the foreign keys forbid a dangling reference; "
					+ Options.OPTION_DELETE_CLEAR_REFERENCES + " removes the references instead";
			getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, message, getURI()));
			throw new IOException(message);
		}
		return Options.isDeleteClearReferences(options);
	}

	/** Refuses the delete while a required single-valued reference points at one of the objects. */
	private void refuseRequiredReferences(EntityManager em, Server server, List<EObject> objects) throws IOException {
		String required = findRequiredReference(em, server, objects);
		if (nonNull(required)) {
			String message = "Cannot delete: the required reference " + required
					+ " points at one of these objects, and clearing it would leave its holder invalid";
			getErrors().add(PersistenceDiagnostic.error(PersistenceDiagnostic.CODE_REFERENTIAL_INTEGRITY,
					DIAGNOSTIC_SOURCE, message, getURI(), null));
			throw new IOException(message);
		}
	}

	/**
	 * The first required single-valued reference ({@code lowerBound >= 1}) whose foreign key
	 * holds one of the objects' keys, as {@code Type.reference}, or {@code null} (issue #347).
	 */
	private static String findRequiredReference(EntityManager em, Server server, List<EObject> objects) {
		if (isNull(server)) {
			return null;
		}
		DatasourcePlatform platform = (DatasourcePlatform) server.getDatasourcePlatform();
		for (Map.Entry<ClassDescriptor, List<Object>> target : keysByDescriptor(server, objects).entrySet()) {
			for (ClassDescriptor holder : server.getDescriptors().values()) {
				for (DatabaseMapping mapping : holder.getMappings()) {
					if (mapping instanceof OneToOneMapping reference && reference.isForeignKeyRelationship()
							&& !reference.isReadOnly() && refersTo(reference, target.getKey())
							&& isRequired(holder, reference, objects.get(0).eClass())) {
						for (DatabaseField foreignKey : reference.getForeignKeyFields()) {
							String sql = "SELECT COUNT(*) FROM "
									+ holder.getDefaultTable().getQualifiedNameDelimited(platform)
									+ " WHERE " + foreignKey.getNameDelimited(platform) + " IN ("
									+ placeholders(target.getValue().size()) + ")";
							var count = em.createNativeQuery(sql);
							bind(count::setParameter, target.getValue());
							if (((Number) count.getSingleResult()).longValue() > 0) {
								return holder.getAlias() + "." + reference.getAttributeName();
							}
						}
					}
				}
			}
		}
		return null;
	}

	/**
	 * Removes every reference to the objects (issue #347), in the running transaction: a foreign
	 * key pointing at one of them is set to NULL, a join row naming one of them as target is
	 * deleted. Returns the descriptors whose rows changed, for the cache.
	 */
	private static Set<ClassDescriptor> clearInboundReferences(EntityManager em, Server server, List<EObject> objects,
			int chunkSize) {
		Set<ClassDescriptor> changed = new HashSet<>();
		if (isNull(server)) {
			return changed;
		}
		DatasourcePlatform platform = (DatasourcePlatform) server.getDatasourcePlatform();
		for (Map.Entry<ClassDescriptor, List<Object>> target : keysByDescriptor(server, objects).entrySet()) {
			for (ClassDescriptor holder : server.getDescriptors().values()) {
				for (DatabaseMapping mapping : holder.getMappings()) {
					if (mapping.isReadOnly()) {
						continue;
					}
					if (mapping instanceof OneToOneMapping reference && reference.isForeignKeyRelationship()
							&& refersTo(reference, target.getKey())) {
						for (DatabaseField foreignKey : reference.getForeignKeyFields()) {
							String column = foreignKey.getNameDelimited(platform);
							String table = holder.getDefaultTable().getQualifiedNameDelimited(platform);
							for (List<Object> batch : chunked(target.getValue(), chunkSize)) {
								var update = em.createNativeQuery("UPDATE " + table + " SET " + column + " = NULL WHERE "
										+ column + " IN (" + placeholders(batch.size()) + ")");
								bind(update::setParameter, batch);
								update.executeUpdate();
							}
						}
						changed.add(holder);
					} else if (mapping instanceof ManyToManyMapping links && refersTo(links, target.getKey())) {
						String table = links.getRelationTable().getQualifiedNameDelimited(platform);
						for (DatabaseField targetKey : links.getTargetRelationKeyFields()) {
							String column = targetKey.getNameDelimited(platform);
							for (List<Object> batch : chunked(target.getValue(), chunkSize)) {
								var delete = em.createNativeQuery("DELETE FROM " + table + " WHERE " + column + " IN ("
										+ placeholders(batch.size()) + ")");
								bind(delete::setParameter, batch);
								delete.executeUpdate();
							}
						}
						changed.add(holder);
					}
				}
			}
		}
		return changed;
	}

	/** The objects' single keys, grouped by their descriptor; a composite key is not cleared by key. */
	private static Map<ClassDescriptor, List<Object>> keysByDescriptor(Server server, List<EObject> objects) {
		Map<ClassDescriptor, List<Object>> keys = new LinkedHashMap<>();
		for (EObject object : objects) {
			Object key = findKey(object);
			ClassDescriptor descriptor = server.getDescriptorForAlias(object.eClass().getName());
			if (key instanceof Object[]) {
				throw new UnsupportedOperationException(Options.OPTION_DELETE_CLEAR_REFERENCES
						+ " is not served for the composite key of " + object.eClass().getName());
			}
			if (nonNull(key) && nonNull(descriptor)) {
				keys.computeIfAbsent(descriptor, k -> new ArrayList<>()).add(key);
			}
		}
		return keys;
	}

	private static boolean refersTo(ForeignReferenceMapping mapping, ClassDescriptor target) {
		ClassDescriptor referenced = mapping.getReferenceDescriptor();
		return nonNull(referenced) && referenced.getJavaClass().isAssignableFrom(target.getJavaClass());
	}

	private static boolean isRequired(ClassDescriptor holder, OneToOneMapping mapping, EClass anyOfTheModel) {
		if (!(anyOfTheModel.getEPackage().getEClassifier(holder.getAlias()) instanceof EClass holderClass)) {
			return false;
		}
		return holderClass.getEStructuralFeature(mapping.getAttributeName()) instanceof EReference reference
				&& reference.isRequired();
	}

	private static String placeholders(int count) {
		StringBuilder builder = new StringBuilder();
		for (int i = 1; i <= count; i++) {
			builder.append(i > 1 ? ", ?" : "?").append(i);
		}
		return builder.toString();
	}

	private static void bind(BiConsumer<Integer, Object> parameter, List<Object> values) {
		for (int i = 0; i < values.size(); i++) {
			parameter.accept(i + 1, values.get(i));
		}
	}

	private static <T> List<List<T>> chunked(List<T> values, int size) {
		if (values.size() <= size) {
			return List.of(values);
		}
		List<List<T>> chunks = new ArrayList<>();
		for (int from = 0; from < values.size(); from += size) {
			chunks.add(values.subList(from, Math.min(values.size(), from + size)));
		}
		return chunks;
	}

	/**
	 * A delete that clears references refused by a required one, on the command path, where it
	 * surfaces from inside the match loop (issue #347) — classified like a foreign-key refusal.
	 */
	/** A delete the outcome check refuses (issue #371), classified for the diagnostic. */
	private static final class DeleteRefusal extends RuntimeException {

		private static final long serialVersionUID = 1L;

		private final int code;

		DeleteRefusal(int code, String message) {
			super(message);
			this.code = code;
		}
	}

	private static final class RequiredReferenceException extends RuntimeException {

		private static final long serialVersionUID = 1L;

		RequiredReferenceException(String message) {
			super(message);
		}
	}

	/** Drops the rows of the descriptors whose references were cleared from the shared cache. */
	private static void evictCleared(Server server, Set<ClassDescriptor> cleared) {
		if (isNull(server)) {
			return;
		}
		for (ClassDescriptor descriptor : cleared) {
			ClassDescriptor root = descriptor.hasInheritance()
					? descriptor.getInheritancePolicy().getRootParentDescriptor()
					: descriptor;
			server.getIdentityMapAccessor().initializeIdentityMap(root.getJavaClass());
		}
	}

	/** After a command cleared references match by match: every descriptor that can hold one. */
	private static void evictAllReferring(Server server) {
		if (isNull(server)) {
			return;
		}
		Set<ClassDescriptor> referring = new HashSet<>();
		for (ClassDescriptor descriptor : server.getDescriptors().values()) {
			for (DatabaseMapping mapping : descriptor.getMappings()) {
				if (mapping instanceof OneToOneMapping || mapping instanceof ManyToManyMapping) {
					referring.add(descriptor);
				}
			}
		}
		evictCleared(server, referring);
	}

	/**
	 * Takes an object that is about to be removed out of the opposite collections of its
	 * bidirectional non-containment references (issue #326). The merge makes the targets
	 * managed with their opposite collection still holding the object, and non-containment
	 * references cascade {@code PERSIST}: at flush the removed object is reachable from a managed
	 * entity through that cascade and is persisted again — the delete was silently undone.
	 * Unsetting the reference lets EMF remove the object from the opposite side.
	 */
	private static void detachFromOpposites(EObject object, List<EObject> opposites) {
		for (EReference reference : object.eClass().getEAllReferences()) {
			if (reference.isContainment() || reference.isContainer() || isNull(reference.getEOpposite())
					|| !reference.isChangeable() || reference.isDerived() || !object.eIsSet(reference)) {
				continue;
			}
			Object value = object.eGet(reference, false);
			if (value instanceof EObject target) {
				opposites.add(target);
			} else if (value instanceof List<?> targets) {
				targets.stream().filter(EObject.class::isInstance).map(EObject.class::cast).forEach(opposites::add);
			}
			object.eUnset(reference);
		}
	}

	/**
	 * Evicts the types of the given updated owners and of everything they can contain from the
	 * shared cache (issue #338).
	 */
	private static void evictContainmentTypes(Server server, List<EObject> owners) {
		if (owners.isEmpty() || isNull(server)) {
			return;
		}
		Set<EClass> types = new LinkedHashSet<>();
		owners.forEach(owner -> collectContainmentTypes(owner.eClass(), types));
		for (EClass type : types) {
			ClassDescriptor descriptor = server.getDescriptorForAlias(type.getName());
			if (nonNull(descriptor)) {
				// removed, not only invalidated: the merge leaves entries without an object for
				// the new children, and an invalidated entry is still found and read as null;
				// a child descriptor shares the identity map of its hierarchy root
				ClassDescriptor owning = descriptor.isChildDescriptor()
						? descriptor.getInheritancePolicy().getRootParentDescriptor()
						: descriptor;
				server.getIdentityMapAccessor().initializeIdentityMap(owning.getJavaClass());
			}
		}
	}

	private static void collectContainmentTypes(EClass type, Set<EClass> types) {
		if (!types.add(type)) {
			return;
		}
		for (EReference reference : type.getEAllContainments()) {
			collectContainmentTypes(reference.getEReferenceType(), types);
		}
	}

	/**
	 * Evicts the targets whose opposite collections lost a deleted object from the shared cache
	 * (issue #326). A target whose collection was not instantiated in the deleting transaction
	 * keeps the deleted object in its cached copy, and the next merge of that copy — deleting the
	 * target, say — inserted the deleted rows again. Evicted, the next read builds the collection
	 * from the database.
	 */
	private static void evictFromSharedCache(EntityManager em, List<EObject> targets) {
		if (targets.isEmpty()) {
			return;
		}
		Cache cache = em.getEntityManagerFactory().getCache();
		for (EObject target : targets) {
			Object key = findKey(target);
			if (nonNull(key) && !target.eIsProxy()) {
				cache.evict(target.getClass(), key);
			}
		}
	}

	/**
	 * The contents EMF notifies as unloaded, taken from the raw list (issue #407): the default
	 * goes through {@link #getContents()}, which populates a not yet populated resource first —
	 * a full load on the way out, and a failure once the unit has closed its entity manager.
	 */
	@Override
	protected List<EObject> getUnloadingContents() {
		return new BasicEList.FastCompare<>(super.getContents());
	}

	@Override
	protected void doUnload() {
		isLoaded = false;
		loadRequested = false;
		contentsPopulated = false;
		resolvedByFragment = false;
		loadOptions = null;
		// Raw list access — a resource being unloaded must not first re-populate.
		EList<EObject> raw = super.getContents();
		if (!raw.isEmpty()) {
			// clearing an empty contents list counts as loading it in EMF and flips isLoaded back
			// on — the case of a resource unloaded before it populated (issue #407)
			raw.clear();
		}
		isLoaded = false;
	}

	/**
	 * The URI fragment of a contained object is its EMF id — this is what other
	 * resources (XMI hrefs, codec-based backends like Mongo) embed as the reference
	 * target, making written cross-backend references id-based
	 * ({@code jpa://<pu>/<Entity>#<id>}).
	 */
	@Override
	public String getURIFragment(EObject eObject) {
		// composite-id types use the k1=v1,k2=v2 shape (issue #109) — EcoreUtil.getID
		// would return only the first component and could not round-trip
		String id = CompositeIds.fragment(eObject);
		if (isNull(id)) {
			return super.getURIFragment(eObject);
		}
		// A cross-document containment child lives in THIS resource's contents tree but in its
		// own table, so a bare id would name the wrong one: the URI's resource segment says
		// Place while the row is a GeoPoint, and nothing resolves it (issue #130). Qualifying
		// the fragment with the containing reference carries the missing type information —
		// the reference names the feature of the owner, and its target type is the table. The
		// shape is the backend's established one, already produced by the indirection policy
		// for lazy non-containment targets.
		EReference containment = eObject.eContainmentFeature();
		if (nonNull(containment) && !isOwnEntityType(eObject.eClass())) {
			EAttribute idAttribute = eObject.eClass().getEIDAttribute();
			if (nonNull(idAttribute)) {
				return "//" + containment.getName() + "/" + idAttribute.getName() + "/" + id;
			}
		}
		return id;
	}

	/** Whether the type is the one this resource's URI addresses. */
	private boolean isOwnEntityType(EClass eClass) {
		String entityName = getEntityName();
		return nonNull(entityName) && entityName.equals(eClass.getName());
	}

	/**
	 * Resolves proxy fragments. Two fragment shapes are supported:
	 * <ul>
	 * <li>{@code //refName/idAttr/idValue} — the persistence proxy format</li>
	 * <li>{@code <idValue>} — a plain id (written by {@link #getURIFragment}, e.g. in
	 *     cross-backend references from Mongo or XMI documents)</li>
	 * </ul>
	 * Path fragments ({@code /0}, …) are delegated to the EMF default.
	 */
	@Override
	public EObject getEObject(String uriFragment) {
		if (isNull(uriFragment) || uriFragment.isEmpty()) {
			return super.getEObject(uriFragment);
		}
		String idValue;
		String referenceName = null;
		if (uriFragment.startsWith("//")) {
			// Fragment format: //refName/idAttrName/idValue
			String[] parts = uriFragment.substring(2).split("/");
			if (parts.length < 3) {
				return super.getEObject(uriFragment);
			}
			referenceName = parts[0];
			idValue = parts[2];
		} else if (uriFragment.startsWith("/")) {
			// Path-based fragment — EMF default semantics
			return super.getEObject(uriFragment);
		} else {
			idValue = uriFragment;
		}
		// The reference name carries the type when the fragment points at something that is
		// NOT of this resource's type — a cross-document containment child (issue #130). It
		// names a feature of the owner, so it only applies when this resource addresses the
		// owner; for the indirection policy's proxy URIs the resource segment already names
		// the target type and the lookup below correctly finds nothing, falling back.
		String entityName = targetEntityName(referenceName);
		try (Lease lease = unit.lease()) {
			ClassDescriptor descriptor = getDescriptor(entityName);
			if (isNull(descriptor)) {
				getWarnings().add(PersistenceDiagnostic.warning(DIAGNOSTIC_SOURCE, 
						"No descriptor for entity '" + entityName + "' — cannot resolve fragment "
						+ uriFragment, getURI()));
				return null;
			}
			Object typedId;
			try {
				typedId = convertId(idValue, descriptor);
			} catch (NumberFormatException e) {
				getWarnings().add(PersistenceDiagnostic.warning(DIAGNOSTIC_SOURCE, 
						"Cannot convert id '" + idValue + "' for fragment " + uriFragment
						+ ": " + e.getMessage(), getURI(), e));
				return null;
			}
			EntityManager em = lease.createEntityManager();
			try {
				return findAndCache(em, descriptor, typedId, idValue);
			} finally {
				em.close();
			}
		} catch (RuntimeException e) {
			getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, 
					"Failed to resolve fragment " + uriFragment + ": " + e.getMessage(),
					getURI(), e));
			return null;
		}
	}

	/**
	 * Keyed {@code em.find} plus the standard EMF caching pattern: the resolved object is
	 * attached to this resource's <em>raw</em> contents so it has an {@code eResource()}
	 * and later accesses need no DB round-trip.
	 */
	/**
	 * The entity to resolve a fragment against: the target type of {@code referenceName} when
	 * that is a reference of this resource's own type, otherwise this resource's type.
	 */
	private String targetEntityName(String referenceName) {
		String entityName = getEntityName();
		if (isNull(referenceName) || isNull(entityName)) {
			return entityName;
		}
		ClassDescriptor descriptor = getDescriptor(entityName);
		if (isNull(descriptor)
				|| !(descriptor.getInstantiationPolicy() instanceof EInstantiationPolicy policy)) {
			return entityName;
		}
		EClass ownType = policy.getEClass();
		if (isNull(ownType)) {
			return entityName;
		}
		EStructuralFeature feature = ownType.getEStructuralFeature(referenceName);
		if (feature instanceof EReference reference && nonNull(reference.getEReferenceType())) {
			return reference.getEReferenceType().getName();
		}
		return entityName;
	}

	private EObject findAndCache(EntityManager em, ClassDescriptor descriptor, Object typedId, String key) {
		// one object per id in a resource (#337): resolving a fragment of an object the
		// resource already holds — an opposite's proxy back to it, say — returns that object;
		// a second instance would carry the old state, and a save would write it over the change
		for (EObject held : super.getContents()) {
			if (descriptor.getJavaClass().isInstance(held) && key.equals(CompositeIds.fragment(held))) {
				return held;
			}
		}
		Object result = em.find(descriptor.getJavaClass(), typedId);
		if (result instanceof EObject resolved) {
			// Add the resolved object to this resource's contents so it has
			// an eResource() and can be found on subsequent accesses without
			// hitting the database again. This is the standard EMF pattern
			// for proxy resolution via ResourceSet → Resource → getEObject.
			// Use the raw contents list (super.getContents()) so caching a
			// single keyed resolution never triggers the deferred full-table
			// population — that is the whole point of the lazy resource (#17).
			EList<EObject> raw = super.getContents();
			if (isNull(resolved.eResource()) && !raw.contains(resolved)) {
				raw.add(resolved);
				resolvedByFragment |= !contentsPopulated;
			}
			return resolved;
		}
		return null;
	}

	/*
	 * (non-Javadoc)
	 * @see org.eclipse.fennec.persistence.resource.StreamingResource#stream()
	 */
	// -------------------------------------------------------------- commands

	/** The JPA backend serves the full write surface — one static declaration (issue #114). */
	private static final CommandCapabilities COMMAND_CAPABILITIES = CommandCapabilitiesBuilder.create()
			.support(CommandFeature.INSERT, CommandFeature.DELETE_BY_SELECTOR,
					CommandFeature.UPDATE_BY_SELECTOR)
			.build();

	/**
	 * Store features (issue #134): the JPA unit of work always brackets writes atomically, so
	 * unlike mongo this needs no deployment probe — a relational connection either has
	 * transactions or is not a JPA target.
	 */
	private static final StoreCapabilities STORE_CAPABILITIES = StoreCapabilitiesBuilder.create()
			.support(StoreFeature.TRANSACTION_BRACKET, StoreFeature.DELETE_CLEAR_REFERENCES)
			.build();

	@Override
	public long execute(Command command) throws IOException {
		return execute(command, null, null);
	}

	@Override
	public long execute(Command command, Map<String, Object> parameters, Map<?, ?> options)
			throws IOException {
		requireNonNull(command, "command must not be null");
		if (command instanceof InsertCommand insert) {
			for (EObject payload : insert.getObjects()) {
				ensureCommandSupported(CommandFeature.INSERT, payload.eClass());
			}
			return executeInsert(insert);
		}
		if (command instanceof DeleteCommand delete) {
			ensureCommandSupported(CommandFeature.DELETE_BY_SELECTOR, delete.getSelector().getFrom());
			return executeDelete(delete, parameters, options);
		}
		if (command instanceof UpdateCommand update) {
			ensureCommandSupported(CommandFeature.UPDATE_BY_SELECTOR, update.getSelector().getFrom());
			return executeUpdate(update, parameters, options);
		}
		throw new IOException("Unsupported command " + command.eClass().getName());
	}

	/**
	 * The effective capabilities of this resource (issue #134): the query vocabulary comes from
	 * the processor that would translate a query here, so overriding the processor changes what
	 * this resource declares. Command and store are static on JPA — nothing about a relational
	 * connection narrows them per deployment.
	 */
	@Override
	public PersistenceCapabilities capabilities() {
		return PersistenceCapabilities.of(queryProcessor.capabilities(), COMMAND_CAPABILITIES,
				STORE_CAPABILITIES);
	}

	/**
	 * Refuses an undeclared command feature before any work (issue #114): a Diagnostic
	 * naming the {@link CommandFeature} lands in the resource errors before the
	 * IOException — 'refused' stays distinguishable from 'failed'.
	 */
	private void ensureCommandSupported(CommandFeature feature, EClass target) throws IOException {
		if (!COMMAND_CAPABILITIES.supports(feature, target)) {
			String message = "Command feature " + feature.getName() + " is not supported by this"
					+ " jpa resource for EClass '" + target.getName() + "'";
			getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, message, getURI(), null));
			throw new IOException(message);
		}
	}

	/** The open command bracket (issue #108); resources are single-threaded per EMF semantics. */
	private JpaCommandTransaction activeTransaction;

	@Override
	public CommandTransaction begin() throws IOException {
		if (nonNull(activeTransaction)) {
			throw new IOException("A command transaction is already open on this resource"
					+ " — commit or close it before opening another");
		}
		Lease lease = leaseChecked();
		try {
			EntityManager em = lease.createEntityManager();
			em.getTransaction().begin();
			activeTransaction = new JpaCommandTransaction(lease, em);
			return activeTransaction;
		} catch (RuntimeException e) {
			lease.close();
			getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE,
					"Cannot open command transaction: " + e.getMessage(), getURI(), e));
			throw new IOException("Cannot open command transaction: " + e.getMessage(), e);
		}
	}

	/**
	 * The JPA command bracket (issue #108): one {@code EntityTransaction} spans every
	 * command executed until commit/rollback — the OData {@code $batch} atomicity-group
	 * contract. Types whose references were patched are remembered for the shared-cache
	 * identity-map drop (issue #107), which must happen only on commit.
	 */
	private final class JpaCommandTransaction implements CommandTransaction {

		private final Lease lease;
		private final EntityManager em;
		private final Set<Class<?>> referencePatchedTypes = new HashSet<>();
		private boolean closed;

		private JpaCommandTransaction(Lease lease, EntityManager em) {
			this.lease = lease;
			this.em = em;
		}

		@Override
		public void commit() throws IOException {
			if (closed) {
				throw new IOException("The command transaction is already closed");
			}
			try {
				em.getTransaction().commit();
			} catch (RuntimeException e) {
				rollbackQuietly();
				getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE,
						"Command transaction commit failed: " + e.getMessage(), getURI(), e));
				throw new IOException("Command transaction commit failed: " + e.getMessage(), e);
			} finally {
				cleanup();
			}
			// see executeUpdate: collection merges accumulate, removals need a fresh build
			// from the database (issue #107) — and the commit is through by now (issue #395)
			dropIdentityMaps(getServer(), referencePatchedTypes);
		}

		@Override
		public void rollback() {
			if (closed) {
				return;
			}
			rollbackQuietly();
			cleanup();
		}

		@Override
		public void close() {
			if (!closed) {
				rollback();
			}
		}

		private void rollbackQuietly() {
			try {
				if (em.getTransaction().isActive()) {
					em.getTransaction().rollback();
				}
			} catch (RuntimeException e) {
				LOG.log(Level.FINE, "Command transaction rollback failed", e);
			}
		}

		private void cleanup() {
			closed = true;
			try {
				em.close();
			} catch (RuntimeException e) {
				LOG.log(Level.FINE, "Closing the command transaction EntityManager failed", e);
			}
			lease.close();
			activeTransaction = null;
		}
	}

	/**
	 * Insert = the resource's save semantics over copies of the contained payload.
	 * Non-containment references to EXISTING targets bind by id (issue #107): verified
	 * via keyed find, rebound on the copies — including the bidirectional references
	 * the EMF copier drops; unknown or id-less targets refuse.
	 */
	private long executeInsert(InsertCommand insert) throws IOException {
		EcoreUtil.Copier copier = new EcoreUtil.Copier();
		List<EObject> copies = new ArrayList<>(copier.copyAll(insert.getObjects()));
		copier.copyReferences();
		if (nonNull(activeTransaction)) {
			// bracketed insert (issue #108): persist through the bracket's EntityManager
			EntityManager em = activeTransaction.em;
			try {
				ChangeTemplates.bindInsertReferences(copier, insertBindingResolver(em));
				Server server = serverOf(activeTransaction.lease);
				Function<EObject, EObject> entityFactory = entityFactory(server);
				aheadOfTurn.clear();
				for (EObject copy : copies) {
					EObject source = nonNull(server) ? toManagedEntity(copy, server, entityFactory) : copy;
					// no preload here: a bracketed insert carries the payload it was handed,
					// and Map.of() keeps upsert on its em.find path unchanged
					upsert(em, source, copy, server, Map.of());
				}
				return copies.size();
			} catch (QueryException | RuntimeException e) {
				getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, "Insert rejected: " + e.getMessage(), getURI(), e));
				throw new IOException("Insert rejected: " + e.getMessage(), e);
			} finally {
				aheadOfTurn.clear();
				// copies of the payload, not the caller's objects — and the bracket commits later
				callerReferences.clear();
			}
		}
		try (Lease lease = leaseChecked(); EntityManager em = lease.createEntityManager()) {
			ChangeTemplates.bindInsertReferences(copier, insertBindingResolver(em));
		} catch (QueryException e) {
			getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, "Insert rejected: " + e.getMessage(), getURI(), e));
			throw new IOException("Insert rejected: " + e.getMessage(), e);
		}
		getContents().addAll(copies);
		try {
			// not save(): the payload's references were bound by id above, and an unbound one
			// already refused the insert — the resource-level target check (#352) would refuse
			// the id stubs this API exists to accept (#107)
			getErrors().clear();
			getWarnings().clear();
			refuseDuplicateIds();
			saveLeased(null);
		} finally {
			getContents().clear();
		}
		return copies.size();
	}

	/** Delete = selector-scoped bulk DELETE (concept §14: Delete = query selector). */
	private long executeDelete(DeleteCommand delete, Map<String, Object> parameters, Map<?, ?> options)
			throws IOException {
		JpaQueryPlan plan;
		try {
			guardPlainSelector(delete.getSelector());
			plan = JpaQueries.translate(queryProcessor, delete.getSelector(),
					delete.getSelector().getFrom(), converters, parameters, null);
		} catch (QueryException e) {
			getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, "Delete selector rejected: " + e.getMessage(), getURI(), e));
			throw new IOException("Delete selector rejected: " + e.getMessage(), e);
		}
		int chunkSize = Options.getWriteChunkSize(options);
		boolean clearReferences = clearReferences(options);
		if (nonNull(activeTransaction)) {
			try {
				// inside a bracket the EntityManager is the caller's; flush, never clear
				return deleteCore(plan, activeTransaction.em, chunkSize, false,
						clearReferences ? serverOf(activeTransaction.lease) : null);
			} catch (QueryException | RuntimeException e) {
				getErrors().add(PersistenceDiagnostic.error(refusalCode(e), DIAGNOSTIC_SOURCE,
						"Delete failed: " + e.getMessage(), getURI(), e));
				throw new IOException("Delete failed for selector on '" + plan.jpql() + "'", e);
			}
		}
		try (Lease lease = leaseChecked(); EntityManager em = lease.createEntityManager()) {
			em.getTransaction().begin();
			try {
				Server server = serverOf(lease);
				long deleted = deleteCore(plan, em, chunkSize, true, clearReferences ? server : null);
				em.getTransaction().commit();
				if (clearReferences) {
					evictAllReferring(server);
				}
				return deleted;
			} catch (QueryException | RuntimeException e) {
				if (em.getTransaction().isActive()) {
					em.getTransaction().rollback();
				}
				getErrors().add(PersistenceDiagnostic.error(refusalCode(e), DIAGNOSTIC_SOURCE,
						"Delete failed: " + e.getMessage(), getURI(), e));
				throw new IOException("Delete failed for selector on '" + plan.jpql() + "'", e);
			}
		}
	}

	/**
	 * Streams the matches and removes children-first: a JPQL bulk DELETE bypasses cascade
	 * semantics and trips containment FK constraints — the entities are EObjects, so the
	 * containment tree is generically walkable.
	 * <p>
	 * Streamed rather than loaded in one list since issue #227: the previous
	 * {@code getResultList()} materialised every match, so a selector over a large table ran
	 * out of heap before it could commit.
	 */
	private long deleteCore(JpaQueryPlan plan, EntityManager em, int chunkSize, boolean mayClear,
			Server clearReferencesWith) throws QueryException {
		return forEachMatch(plan, em, chunkSize, mayClear, eObject -> {
			if (nonNull(clearReferencesWith)) {
				// per match, as the removal is (issue #347); the refusal a required reference
				// raises rolls the whole command back
				List<EObject> one = List.of(eObject);
				String required = findRequiredReference(em, clearReferencesWith, one);
				if (nonNull(required)) {
					throw new RequiredReferenceException("Cannot delete " + eObject.eClass().getName() + " '"
							+ EcoreUtil.getID(eObject) + "': the required reference " + required + " points at it");
				}
				clearInboundReferences(em, clearReferencesWith, one, Integer.MAX_VALUE);
			}
			removeChildrenFirst(em, eObject);
		});
	}

	/** Update = selector + UpdateTemplate per match (concept §14, patch-apply engine §18.1). */
	private long executeUpdate(UpdateCommand update, Map<String, Object> parameters, Map<?, ?> options)
			throws IOException {
		JpaQueryPlan plan;
		try {
			guardPlainSelector(update.getSelector());
			ChangeTemplates.validate(update.getTemplate(), update.getSelector().getFrom());
			plan = JpaQueries.translate(queryProcessor, update.getSelector(),
					update.getSelector().getFrom(), converters, parameters, null);
		} catch (QueryException e) {
			getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, "Update rejected: " + e.getMessage(), getURI(), e));
			throw new IOException("Update rejected: " + e.getMessage(), e);
		}
		int chunkSize = Options.getWriteChunkSize(options);
		if (nonNull(activeTransaction)) {
			try {
				// the identity-map drop belongs to the bracket's COMMIT (issue #108)
				return updateCore(update, plan, activeTransaction.em,
						activeTransaction.referencePatchedTypes::add, chunkSize, false);
			} catch (QueryException | RuntimeException e) {
				getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, "Update failed: " + e.getMessage(), getURI(), e));
				throw new IOException("Update failed for selector on '" + plan.jpql() + "': "
						+ e.getMessage(), e);
			}
		}
		Set<Class<?>> patchedTypes = new HashSet<>();
		long applied;
		try (Lease lease = leaseChecked(); EntityManager em = lease.createEntityManager()) {
			em.getTransaction().begin();
			try {
				applied = updateCore(update, plan, em, patchedTypes::add, chunkSize, true);
				em.getTransaction().commit();
			} catch (QueryException | RuntimeException e) {
				if (em.getTransaction().isActive()) {
					em.getTransaction().rollback();
				}
				getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, "Update failed: " + e.getMessage(), getURI(), e));
				throw new IOException("Update failed for selector on '" + plan.jpql() + "': "
						+ e.getMessage(), e);
			}
		}
		// the accessor's collection writes accumulate by design (AP-47 proxy rebuild paths),
		// so member REMOVALS can never reach the shared-cache original — and invalidation
		// alone refreshes IN PLACE through the same accumulating accessor. Drop the cached
		// instances entirely; the next read builds fresh objects from the database. Outside
		// the try on purpose: the commit is through, nothing here may report it as failed
		// (issue #395).
		dropIdentityMaps(getServer(), patchedTypes);
		return applied;
	}

	/**
	 * Drops the shared-cache identity maps of the given entity classes after a commit
	 * (issues #107, #395).
	 * <p>
	 * A child descriptor of an inheritance hierarchy has no identity map of its own — it shares
	 * the one of its root, and EclipseLink refuses {@code initializeIdentityMap} on the child
	 * (EclipseLink-7017). So the drop goes to the root, which also takes the sibling types'
	 * entries with it; that is the price of sharing one map and harmless, the next read
	 * rebuilds them.
	 * <p>
	 * Runs after the commit, so it never throws: if a map cannot be dropped, every map is,
	 * because a stale cache is the one outcome this exists to prevent.
	 */
	private static void dropIdentityMaps(Server server, Collection<Class<?>> types) {
		if (isNull(server) || types.isEmpty()) {
			return;
		}
		for (Class<?> type : types) {
			try {
				ClassDescriptor descriptor = server.getDescriptor(type);
				Class<?> owning = nonNull(descriptor) && descriptor.isChildDescriptor()
						? descriptor.getInheritancePolicy().getRootParentDescriptor().getJavaClass()
						: type;
				server.getIdentityMapAccessor().initializeIdentityMap(owning);
			} catch (RuntimeException e) {
				LOG.log(Level.WARNING, e, () -> "Cannot drop the shared-cache identity map of " + type.getName()
						+ " after commit — dropping all identity maps instead");
				server.getIdentityMapAccessor().initializeAllIdentityMaps();
				return;
			}
		}
	}

	/**
	 * Loads the matches and patches them managed — the template addresses features
	 * generically, so EclipseLink's change detection persists the delta on commit.
	 * Reference-patched entity classes are reported for the post-commit identity-map
	 * drop (issue #107).
	 */
	private long updateCore(UpdateCommand update, JpaQueryPlan plan, EntityManager em,
			Consumer<Class<?>> referencePatched, int chunkSize, boolean mayClear) throws QueryException {
		// A template that only assigns literals to plain attributes is one UPDATE statement —
		// no load, no patch, no write-back, and nothing to chunk (issue #228). Anything that
		// needs a reference resolved keeps the load-and-patch path below.
		Map<EAttribute, Object> assignments =
				ChangeTemplates.setBasedAssignments(update.getTemplate(), update.getSelector().getFrom());
		if (nonNull(assignments) && !assignments.isEmpty()) {
			Long applied = updateBySet(em, plan, assignments, referencePatched);
			if (nonNull(applied)) {
				return applied;
			}
			// the plan did not have the shape the statement builder needs; fall through
		}
		ReferenceResolver resolver = referenceResolver(em);
		// the first match's concrete class, kept for the identity-map drop below — the stream
		// no longer has a list to index into (issue #227)
		Class<?>[] firstType = new Class<?>[1];
		long applied = forEachMatch(plan, em, chunkSize, mayClear, eObject -> {
			if (isNull(firstType[0])) {
				firstType[0] = eObject.getClass();
			}
			ChangeTemplates.apply(update.getTemplate(), eObject, resolver);
		});
		if (applied > 0 && hasReferenceEntries(update.getTemplate())) {
			referencePatched.accept(firstType[0]);
		}
		return applied;
	}

	/** {@code SELECT <alias> FROM <Entity> <alias>[ WHERE …]} — what a plain command selector renders to. */
	private static final Pattern PLAIN_SELECT = Pattern.compile(
			"\\s*SELECT\\s+(\\w+)\\s+FROM\\s+(\\w+)\\s+(\\w+)\\s*(WHERE\\s+.*)?",
			Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

	/**
	 * Runs a qualifying template as one {@code UPDATE} statement (issue #228), or returns
	 * {@code null} when the plan does not have the shape this can rewrite.
	 * <p>
	 * Two statements rather than one, deliberately. {@code executeUpdate} returns what the
	 * driver calls affected rows, and the flavors disagree about it — MariaDB reports rows
	 * <em>changed</em> unless told otherwise, so assigning a value a row already holds would
	 * count differently there than on H2 or PostgreSQL. The load path counts matches, so this
	 * counts matches too, and pays a {@code COUNT} for an answer that means the same thing
	 * everywhere.
	 * <p>
	 * The statement bypasses the persistence context and the shared cache by definition, which
	 * is why the type is reported for the identity-map drop exactly as a reference patch is
	 * (issue #107): objects already read would otherwise keep their old values indefinitely.
	 * <p>
	 * Falls back rather than guessing: if the generated JPQL is not the plain
	 * {@code SELECT … FROM … [WHERE …]} the command guard permits, this returns {@code null}
	 * and the caller loads and patches as before.
	 */
	private Long updateBySet(EntityManager em, JpaQueryPlan plan, Map<EAttribute, Object> assignments,
			Consumer<Class<?>> referencePatched) {
		Matcher matcher = PLAIN_SELECT.matcher(plan.jpql());
		if (!matcher.matches()) {
			return null;
		}
		String entity = matcher.group(2);
		String alias = matcher.group(3);
		String where = isNull(matcher.group(4)) ? "" : " " + matcher.group(4);

		jakarta.persistence.Query count = em.createQuery(
				"SELECT COUNT(" + alias + ") FROM " + entity + " " + alias + where);
		plan.parameters().forEach(count::setParameter);
		long matched = ((Number) count.getSingleResult()).longValue();
		if (matched == 0) {
			return 0L;
		}

		StringBuilder sets = new StringBuilder();
		Map<String, Object> values = new LinkedHashMap<>();
		int index = 0;
		for (Map.Entry<EAttribute, Object> assignment : assignments.entrySet()) {
			if (sets.length() > 0) {
				sets.append(", ");
			}
			sets.append(alias).append('.').append(assignment.getKey().getName()).append(" = ");
			if (isNull(assignment.getValue())) {
				// the JPQL literal, not a parameter: a null parameter carries no SQL type and
				// PostgreSQL refuses to guess one (measured — h2 accepts it)
				sets.append("NULL");
				continue;
			}
			String parameter = "fennecSet" + index++;
			sets.append(':').append(parameter);
			values.put(parameter, assignment.getValue());
		}
		jakarta.persistence.Query statement = em.createQuery(
				"UPDATE " + entity + " " + alias + " SET " + sets + where);
		plan.parameters().forEach(statement::setParameter);
		values.forEach(statement::setParameter);
		statement.executeUpdate();

		Server server = getServer();
		if (nonNull(server)) {
			ClassDescriptor descriptor = server.getDescriptorForAlias(entity);
			if (nonNull(descriptor)) {
				referencePatched.accept(descriptor.getJavaClass());
			}
		}
		return matched;
	}

	/**
	 * Streams the matches of a command selector, handing each to {@code action} and flushing
	 * every {@code chunkSize} objects (issue #227).
	 * <p>
	 * A scrollable cursor rather than paging, because paging over a set the statement is
	 * changing is wrong in both directions: a delete makes its own matches disappear, so an
	 * offset skips rows, while an update may or may not, depending on whether the template
	 * touches the selector's predicate — and nothing here knows which. A cursor yields every
	 * row exactly once either way, which is the same reason {@code executeCursor} uses one.
	 * <p>
	 * {@code clear()} happens only outside a command bracket. Inside one the EntityManager
	 * belongs to the caller's transaction (issue #108), and detaching their objects behind
	 * their back would cost more than the memory it saves; the flush still bounds the pending
	 * statement backlog there.
	 *
	 * @param mayClear whether the persistence context may be cleared between chunks
	 * @return how many matches were handed to {@code action}
	 */
	@FunctionalInterface
	private interface MatchAction {
		void accept(EObject match) throws QueryException;
	}

	private long forEachMatch(JpaQueryPlan plan, EntityManager em, int chunkSize, boolean mayClear,
			MatchAction action) throws QueryException {
		TypedQuery<Object> select = em.createQuery(plan.jpql(), Object.class);
		plan.parameters().forEach(select::setParameter);
		DatabaseQuery databaseQuery = select.unwrap(JpaQuery.class).getDatabaseQuery();
		if (!databaseQuery.isReadAllQuery() && !databaseQuery.isDataReadQuery()) {
			// not cursorable; the plain-filter guard makes this the defensive branch rather
			// than an expected one, so it keeps the old load-everything behaviour
			long processed = 0;
			for (Object match : select.getResultList()) {
				if (match instanceof EObject eObject) {
					action.accept(eObject);
					processed++;
				}
			}
			return processed;
		}
		select.setHint(QueryHints.SCROLLABLE_CURSOR, HintValues.TRUE);
		ScrollableCursor cursor = (ScrollableCursor) select.unwrap(JpaQuery.class).getResultCursor();
		long processed = 0;
		try {
			while (cursor.hasNext()) {
				Object match = cursor.next();
				if (!(match instanceof EObject eObject)) {
					continue;
				}
				action.accept(eObject);
				processed++;
				if (processed % chunkSize == 0) {
					em.flush();
					if (mayClear) {
						em.clear();
					}
				}
			}
		} finally {
			cursor.close();
		}
		return processed;
	}

	/**
	 * The per-EClass entity factory of the save pipeline, reused by bracketed inserts. An object
	 * whose class has no descriptor is copied as a plain EObject rather than dropped: it is a
	 * containment child stored encoded in a column of its parent (issue #363), and the column is
	 * read from the copy.
	 */
	private static Function<EObject, EObject> entityFactory(Server server) {
		return nonNull(server)
				? src -> {
					ClassDescriptor desc = server.getDescriptorForAlias(src.eClass().getName());
					return nonNull(desc) ? EDynamicHelper.createInstance(desc) : EcoreUtil.create(src.eClass());
				}
				: null;
	}

	/** Whether any template entry addresses an {@link EReference} of the type (issue #107). */
	private static boolean hasReferenceEntries(UpdateTemplate template) {
		return template.getEntries().stream().anyMatch(entry -> entry.getFeature() instanceof EReference);
	}

	/**
	 * The insert-binding variant of the resolver (issue #107): verifies existence via
	 * the keyed find, but binds a <em>plain</em> id stub instead of the found entity —
	 * a detached EclipseLink instance would be class-detected as "already managed" by
	 * the save pipeline's sanitizing pass and cascade-inserted as a duplicate, while a
	 * plain stub with a usable id takes the {@code em.getReference} FK path.
	 */
	private ReferenceResolver insertBindingResolver(EntityManager em) {
		ReferenceResolver managed = referenceResolver(em);
		return (reference, id) -> {
			if (isNull(managed.resolve(reference, id))) {
				return null;
			}
			EObject stub = EcoreUtil.create(reference.getEReferenceType());
			CompositeIds.setId(stub, id);
			return stub;
		};
	}

	/**
	 * The JPA {@link ReferenceResolver} (issue #107): a keyed find in the command's own
	 * {@link EntityManager}, so the bound target is managed and EclipseLink's change
	 * detection persists the FK on commit.
	 */
	private ReferenceResolver referenceResolver(EntityManager em) {
		return (reference, id) -> {
			String targetType = reference.getEReferenceType().getName();
			ClassDescriptor descriptor = getDescriptor(targetType);
			if (isNull(descriptor)) {
				throw new QueryException("Reference target type '" + targetType
						+ "' is not a known entity of this unit");
			}
			Object found = em.find(descriptor.getJavaClass(), convertId(id, descriptor));
			return found instanceof EObject eObject ? eObject : null;
		};
	}

	/**
	 * Classifies a failed delete: {@link PersistenceDiagnostic#CODE_REFERENTIAL_INTEGRITY} when
	 * the database refused it because something still points at the row, {@code CODE_NONE}
	 * otherwise (issue #229).
	 * <p>
	 * On JPA the refusal arrives as a foreign-key violation rather than as an application-level
	 * check, so unlike mongo there is no message worth improving — the constraint name is
	 * buried in a nested {@link SQLException} and the top-level text can only say the delete
	 * failed. The code is therefore the <em>only</em> way for a consumer to tell this apart from
	 * a connection loss on the same call.
	 * <p>
	 * Recognised by SQLState class {@code 23} (integrity constraint violation), which is
	 * portable across H2, PostgreSQL and MariaDB, rather than by vendor error numbers.
	 */
	private static int refusalCode(Throwable failure) {
		for (Throwable current = failure; nonNull(current); current = current.getCause()) {
			if (current instanceof RequiredReferenceException) {
				return PersistenceDiagnostic.CODE_REFERENTIAL_INTEGRITY;
			}
			if (current instanceof SQLException sql) {
				String state = sql.getSQLState();
				if (nonNull(state) && state.startsWith("23")) {
					return PersistenceDiagnostic.CODE_REFERENTIAL_INTEGRITY;
				}
			}
			if (current.getCause() == current) {
				break;
			}
		}
		return PersistenceDiagnostic.CODE_NONE;
	}

	private void removeChildrenFirst(EntityManager em, EObject object) {
		for (EObject child : List.copyOf(object.eContents())) {
			removeChildrenFirst(em, child);
		}
		em.remove(object);
	}

	/** Command selectors are plain filters — everything shape-changing is refused. */
	private static void guardPlainSelector(Query selector) throws QueryException {
		if (!selector.getSelect().isEmpty() || selector.getApply() != null || !selector.getOrderBy().isEmpty()
				|| selector.getTop() > 0 || selector.getSkip() > 0 || selector.isDistinct()
				|| selector.isCountOnly() || !selector.getExpand().isEmpty()) {
			throw new QueryException(
					"Command selectors must be plain filters — projection/aggregation/ordering/paging are not allowed");
		}
	}

	// -------------------------------------------------------------- querying

	/**
	 * Overrides the {@link QueryProcessor} used by {@link #query(Query, Map, Map)} —
	 * intended for OSGi wiring through the factory; defaults to a local
	 * {@link JpaQueryProcessor} instance (processors are stateless).
	 */
	public void setQueryProcessor(QueryProcessor queryProcessor) {
		this.queryProcessor = requireNonNull(queryProcessor, "queryProcessor must not be null");
	}

	/** The effective processor — package-private so tests can assert the wiring. */
	QueryProcessor queryProcessor() {
		return queryProcessor;
	}

	/** The unit this resource leases from — package-private so tests can assert the wiring. */
	JPAUnit unit() {
		return unit;
	}

	/**
	 * Overrides the {@link ConverterService} used for literal and parameter values in
	 * queries and command selectors (issue #164) — intended for wiring the same service the
	 * persistence unit's mappings were built with; defaults to the stock converter set.
	 */
	public void setConverterService(ConverterService converters) {
		this.converters = requireNonNull(converters, "converters must not be null");
	}

	@Override
	public QueryResult query(Query query) throws IOException {
		return query(query, null, null);
	}

	@Override
	public QueryResult query(String name, Map<String, Object> parameters, Map<?, ?> options) throws IOException {
		requireNonNull(name, "query name must not be null");
		return query(loadNamedQuery(name), parameters, options);
	}

	@Override
	public QueryResult query(Query query, Map<String, Object> parameters, Map<?, ?> options) throws IOException {
		requireNonNull(query, "query must not be null");
		String catalogName;
		try {
			catalogName = PersistedQueries.catalogName(query);
		} catch (QueryException e) {
			getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, "Query rejected: " + e.getMessage(), getURI(), e));
			throw new IOException("Query rejected: " + e.getMessage(), e);
		}
		if (catalogName != null) {
			saveNamedQuery(catalogName, query);
		}
		String entityName = getEntityName();
		if (isNull(entityName)) {
			throw new IOException("Resource URI has no entity segment — cannot query: " + getURI());
		}
		Lease lease = leaseChecked();
		ClassDescriptor descriptor;
		try {
			descriptor = getDescriptor(entityName);
		} catch (RuntimeException e) {
			lease.close();
			throw new IOException("Failed to resolve entity '" + entityName + "'", e);
		}
		if (isNull(descriptor)) {
			lease.close();
			throw new IOException("No descriptor found for entity '" + entityName + "' in " + getURI());
		}
		EClass eClass = descriptor instanceof EClassDescriptor ecd ? EORMHelper.getEClass(ecd.getEntity()) : null;
		if (isNull(eClass)) {
			lease.close();
			throw new IOException("No EClass known for entity '" + entityName + "' in " + getURI());
		}
		JpaQueryPlan plan;
		Query effective;
		try {
			// $root resolves to a value before translation (issue #241): the referenced object
			// is read once and inlined, so the translator never sees a cross-root construct
			effective = RootReferences.inline(query, this::readRootReference);
		} catch (QueryException e) {
			lease.close();
			getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE,
					"Query rejected: " + e.getMessage(), getURI(), e));
			throw new IOException("Query rejected for entity '" + entityName + "': " + e.getMessage(), e);
		}
		try {
			plan = JpaQueries.translate(queryProcessor, effective, eClass, converters, parameters, options);
		} catch (QueryException e) {
			lease.close();
			getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, "Query rejected: " + e.getMessage(), getURI(), e));
			throw new IOException("Query rejected for entity '" + entityName + "': " + e.getMessage(), e);
		}
		if (plan.shape() == QueryShape.COUNT) {
			return executeCount(plan, lease, entityName);
		}
		return executeCursor(plan, lease, entityName);
	}

	/**
	 * Reads the value one {@code $root} reference names (issue #241) — the resource half of
	 * {@link RootReferences}.
	 * <p>
	 * An ordinary keyed read against another entity, expressed as a query so the key predicate
	 * goes through the same translator as everything else rather than through a second,
	 * hand-written path. Two rows are fetched on purpose: the second one is what distinguishes
	 * "the key selects one object" from "the key selects several", and the latter is a query
	 * error rather than a first-row pick.
	 */
	private Object readRootReference(EClass from, Expression key, PropertyPath path) throws QueryException {
		Query lookup = QueryFactory.eINSTANCE.createQuery();
		lookup.setFrom(from);
		lookup.setPredicate(EcoreUtil.copy(key));
		lookup.setTop(2);
		JpaQueryPlan plan = JpaQueries.translate(queryProcessor, lookup, from, converters, null, null);
		try (Lease lookupLease = leaseChecked(); EntityManager em = lookupLease.createEntityManager()) {
			TypedQuery<Object> select = em.createQuery(plan.jpql(), Object.class);
			plan.parameters().forEach(select::setParameter);
			select.setMaxResults(2);
			List<Object> matches = select.getResultList();
			if (matches.isEmpty()) {
				return null;
			}
			if (matches.size() > 1) {
				throw new QueryException("The $root key selects more than one " + from.getName()
						+ " — a root reference must name exactly one object");
			}
			if (!(matches.get(0) instanceof EObject referenced)) {
				return null;
			}
			return valueOf(referenced, path);
		} catch (IOException | RuntimeException e) {
			throw new QueryException("Cannot read the $root reference on '" + from.getName()
					+ "': " + e.getMessage(), e);
		}
	}

	/** Walks a property path over the referenced object; a null on the way yields null. */
	private static Object valueOf(EObject object, PropertyPath path) {
		Object current = object;
		for (EStructuralFeature segment : path.getSegments()) {
			if (!(current instanceof EObject step)) {
				return null;
			}
			current = step.eGet(segment);
		}
		return current == object ? null : current;
	}

	// ------------------------------------------------------- persisted queries

	/** The query catalog table (concept.md §14 saveQuery): name → XMI payload. */
	static final String QUERY_CATALOG_TABLE = "FENNEC_QUERIES";

	private void saveNamedQuery(String name, Query query) throws IOException {
		NamedOperations catalog = namedOperations;
		if (nonNull(catalog)) {
			catalog.store(name, query);
			return;
		}
		saveNamedQueryToTable(name, query);
	}

	private void saveNamedQueryToTable(String name, Query query) throws IOException {
		String xmi;
		try {
			xmi = PersistedQueries.toXmi(query);
		} catch (QueryException e) {
			getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, "Cannot persist query '" + name + "': " + e.getMessage(), getURI(), e));
			throw new IOException("Cannot persist query '" + name + "': " + e.getMessage(), e);
		}
		try (Lease lease = leaseChecked(); EntityManager em = lease.createEntityManager()) {
			em.getTransaction().begin();
			try {
				ensureCatalogTable(em);
				em.createNativeQuery("DELETE FROM " + QUERY_CATALOG_TABLE + " WHERE NAME = ?1")
						.setParameter(1, name).executeUpdate();
				em.createNativeQuery("INSERT INTO " + QUERY_CATALOG_TABLE + " (NAME, XMI) VALUES (?1, ?2)")
						.setParameter(1, name).setParameter(2, xmi).executeUpdate();
				em.getTransaction().commit();
			} catch (RuntimeException e) {
				if (em.getTransaction().isActive()) {
					em.getTransaction().rollback();
				}
				throw e;
			}
		} catch (RuntimeException e) {
			getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, 
					"Failed to persist query '" + name + "': " + e.getMessage(), getURI(), e));
			throw new IOException("Failed to persist query '" + name + "'", e);
		}
	}

	/**
	 * The catalog a named operation is resolved through, when one was set (issue #203).
	 * Unset means the store-native catalog below, which is what every backend used to have as
	 * its only option.
	 */
	private volatile NamedOperations namedOperations;

	/**
	 * Points this resource at a shared named-operation catalog. Set, it replaces the
	 * store-native table for lookups — the table stays the fallback for resources that were
	 * never given one, so nothing that works today stops working.
	 *
	 * @param namedOperations the catalog, or {@code null} to go back to the store-native one
	 */
	public void setNamedOperations(NamedOperations namedOperations) {
		this.namedOperations = namedOperations;
	}

	private Query loadNamedQuery(String name) throws IOException {
		NamedOperations catalog = namedOperations;
		if (nonNull(catalog)) {
			return catalog.lookup(name)
					.filter(Query.class::isInstance)
					.map(Query.class::cast)
					.map(PersistedQueries::forExecution)
					.orElseThrow(() -> new IOException("No query named '" + name
							+ "' in the configured catalog"));
		}
		return loadNamedQueryFromTable(name);
	}

	private Query loadNamedQueryFromTable(String name) throws IOException {
		List<?> rows;
		try (Lease lease = leaseChecked(); EntityManager em = lease.createEntityManager()) {
			em.getTransaction().begin();
			try {
				ensureCatalogTable(em);
				rows = em.createNativeQuery("SELECT XMI FROM " + QUERY_CATALOG_TABLE + " WHERE NAME = ?1")
						.setParameter(1, name).getResultList();
				em.getTransaction().commit();
			} catch (RuntimeException e) {
				if (em.getTransaction().isActive()) {
					em.getTransaction().rollback();
				}
				throw e;
			}
		} catch (RuntimeException e) {
			getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, 
					"Failed to load persisted query '" + name + "': " + e.getMessage(), getURI(), e));
			throw new IOException("Failed to load persisted query '" + name + "'", e);
		}
		if (rows.isEmpty()) {
			throw new IOException("No persisted query named '" + name + "'");
		}
		try {
			return PersistedQueries.fromXmi(name, clobText(rows.get(0)), packageRegistry());
		} catch (QueryException e) {
			getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, 
					"Cannot load persisted query '" + name + "': " + e.getMessage(), getURI(), e));
			throw new IOException("Cannot load persisted query '" + name + "': " + e.getMessage(), e);
		}
	}

	/** The catalog lives outside the mapped model — plain DDL, created on first use. */
	private void ensureCatalogTable(EntityManager em) {
		em.createNativeQuery("CREATE TABLE IF NOT EXISTS " + QUERY_CATALOG_TABLE
				+ " (NAME VARCHAR(255) NOT NULL PRIMARY KEY, XMI " + largeTextType(em) + " NOT NULL)")
				.executeUpdate();
	}

	/**
	 * The connected database's own name for a large character column (issue #154): {@code CLOB} on
	 * H2 and Oracle, {@code TEXT} on PostgreSQL, {@code LONGTEXT} on MySQL and MariaDB.
	 * <p>
	 * Asked of the platform rather than spelled out, because this is the one table whose DDL we
	 * write by hand — everything mapped goes through EclipseLink, which does exactly this lookup.
	 * A hardcoded {@code CLOB} made the catalog unusable on PostgreSQL while every other table
	 * worked, and the flavor axis of #134 is what surfaced it.
	 *
	 * @param em the entity manager whose platform to ask
	 * @return the platform's large-character type, or {@code CLOB} if it cannot be determined
	 */
	private static String largeTextType(EntityManager em) {
		try {
			Platform platform = em.unwrap(Session.class).getDatasourcePlatform();
			if (platform instanceof DatabasePlatform database) {
				// getDatabaseType, not the getFieldTypeDefinition it replaced — that one is
				// @Deprecated(forRemoval) since EclipseLink 4.0.9
				DatabaseType type = database.getDatabaseType(Clob.class);
				if (nonNull(type) && nonNull(type.name()) && !type.name().isBlank()) {
					return type.name();
				}
			}
		} catch (RuntimeException e) {
			// a non-EclipseLink provider, or a platform without the mapping: fall back to the
			// previous literal rather than failing the catalog outright
			LOG.log(Level.FINE, () -> "Cannot determine the large-character type, using CLOB: "
					+ e.getMessage());
		}
		return "CLOB";
	}

	private static String clobText(Object value) {
		if (value instanceof Clob clob) {
			try {
				return clob.getSubString(1, (int) clob.length());
			} catch (SQLException e) {
				throw new WrappedException(e);
			}
		}
		return String.valueOf(value);
	}

	private EPackage.Registry packageRegistry() {
		return getResourceSet() == null ? EPackage.Registry.INSTANCE
				: getResourceSet().getPackageRegistry();
	}

	private QueryResult executeCount(JpaQueryPlan plan, Lease lease, String entityName) throws IOException {
		try (lease; EntityManager em = lease.createEntityManager()) {
			TypedQuery<Long> countQuery = em.createQuery(plan.jpql(), Long.class);
			plan.parameters().forEach(countQuery::setParameter);
			return QueryResults.count(countQuery.getSingleResult());
		} catch (RuntimeException e) {
			getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, 
					"Failed to execute count query on '" + entityName + "': " + e.getMessage(), getURI(), e));
			throw new IOException("Failed to execute count query on '" + entityName + "'", e);
		}
	}

	/**
	 * Executes an OBJECTS or row-shaped plan over a scrollable cursor. The
	 * {@link EntityManager} and lease stay open until the returned result is closed.
	 * <p>
	 * An equality predicate on the entity's ID compiles to an EclipseLink
	 * {@code ReadObjectQuery}, which rejects the scrollable-cursor hint (issue #91) —
	 * such plans fetch their at-most-one result eagerly instead. The branch tests the
	 * <em>produced</em> query type, not the predicate shape, so an AND over a full
	 * composite key that EclipseLink's JPQL compiler also turns into a
	 * {@code ReadObjectQuery} lands here by construction — the selector guarantee of
	 * issue #109 (TCK: {@code compositeIdSelectorResolvesASingleObject}).
	 */
	private QueryResult executeCursor(JpaQueryPlan plan, Lease lease, String entityName) throws IOException {
		EntityManager em = lease.createEntityManager();
		try {
			TypedQuery<?> typedQuery = em.createQuery(plan.jpql(), resultType(plan));
			plan.parameters().forEach(typedQuery::setParameter);
			if (plan.inlineLiterals()) {
				// an expression-valued group key is rendered in both the select list and GROUP BY;
				// bound parameters would become a separate ? per occurrence, which PostgreSQL
				// cannot match as the same expression (issue #156)
				typedQuery.setHint(QueryHints.BIND_PARAMETERS, HintValues.FALSE);
			}
			if (plan.shape() == QueryShape.OBJECTS && !plan.batchFetchPaths().isEmpty()) {
				// to-many expand levels batch-fetch instead of fetch-joining (issue #95);
				// IN batching is cursor-compatible (each row feeds the batch policy)
				typedQuery.setHint(QueryHints.BATCH_TYPE, BatchFetchType.IN);
				for (String path : plan.batchFetchPaths()) {
					typedQuery.setHint(QueryHints.BATCH, path);
				}
			}
			if (plan.skip() > 0) {
				typedQuery.setFirstResult(plan.skip());
			}
			if (plan.limit() > 0) {
				typedQuery.setMaxResults(plan.limit());
			}
			Stream<Object> rows;
			DatabaseQuery databaseQuery = typedQuery.unwrap(JpaQuery.class).getDatabaseQuery();
			if (databaseQuery.isReadAllQuery() || databaseQuery.isDataReadQuery()) {
				typedQuery.setHint(QueryHints.SCROLLABLE_CURSOR, HintValues.TRUE);
				ScrollableCursor cursor = (ScrollableCursor) typedQuery.unwrap(JpaQuery.class).getResultCursor();
				rows = cursorStream(cursor).onClose(() -> {
					cursor.close();
					em.close();
					lease.close();
				});
			} else {
				rows = typedQuery.getResultList().stream().map(Object.class::cast).onClose(() -> {
					em.close();
					lease.close();
				});
			}
			if (plan.shape() == QueryShape.OBJECTS) {
				Stream<EObject> objects = rows
						.filter(EObject.class::isInstance)
						.map(EObject.class::cast);
				return QueryResults.objects(expanding(objects, plan, em));
			}
			Map<List<Object>, List<EObject>> representatives = readRepresentatives(plan, em);
			return QueryResults.rows(plan.shape(),
					rows.map(row -> toRow(row, plan, representatives)));
		} catch (RuntimeException e) {
			em.close();
			lease.close();
			getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, 
					"Failed to execute query on '" + entityName + "': " + e.getMessage(), getURI(), e));
			throw new IOException("Failed to execute query on '" + entityName + "'", e);
		}
	}

	/**
	 * Wraps the object stream so each chunk has its filtered expansions resolved before the
	 * chunk is emitted (issue #238).
	 * <p>
	 * Chunked for the same reason as the mongo side (issue #254): a query over a million rows
	 * must not materialise a million roots to expand them, and the caller's stream has to stay
	 * lazy. Plain expansions never come here — they ride on the fetch joins and batch-fetch
	 * hints of issue #95.
	 *
	 * @param objects the result objects
	 * @param plan the translated query
	 * @param em the entity manager the query runs on
	 * @return the stream, expanded chunk by chunk; the original if nothing is filtered
	 */
	private Stream<EObject> expanding(Stream<EObject> objects, JpaQueryPlan plan, EntityManager em) {
		if (plan.expandPlans().isEmpty()) {
			return objects;
		}
		ResourceSet resourceSet = getResourceSet();
		Iterator<EObject> source = objects.iterator();
		Iterator<EObject> expanded = new Iterator<>() {

			private final List<EObject> chunk = new ArrayList<>();
			private int position;

			@Override
			public boolean hasNext() {
				if (position < chunk.size()) {
					return true;
				}
				chunk.clear();
				position = 0;
				while (chunk.size() < EXPAND_CHUNK && source.hasNext()) {
					chunk.add(source.next());
				}
				if (chunk.isEmpty()) {
					return false;
				}
				JpaExpansions.resolve(chunk, plan.expandPlans(), em, resourceSet);
				return true;
			}

			@Override
			public EObject next() {
				if (!hasNext()) {
					throw new NoSuchElementException();
				}
				return chunk.get(position++);
			}
		};
		return StreamSupport
				.stream(Spliterators.spliteratorUnknownSize(expanded, Spliterator.ORDERED), false)
				.onClose(objects::close);
	}

	private Class<?> resultType(JpaQueryPlan plan) {
		if (plan.shape() == QueryShape.OBJECTS) {
			return Object.class;
		}
		return plan.rowKeys().size() > 1 ? Object[].class : Object.class;
	}

	private Stream<Object> cursorStream(ScrollableCursor cursor) {
		Spliterator<Object> rows = Spliterators.spliteratorUnknownSize(new Iterator<Object>() {
			@Override
			public boolean hasNext() {
				return cursor.hasNext();
			}

			@Override
			public Object next() {
				return cursor.next();
			}
		}, Spliterator.ORDERED | Spliterator.NONNULL);
		return StreamSupport.stream(rows, false);
	}

	private QueryResultRow toRow(Object row, JpaQueryPlan plan,
			Map<List<Object>, List<EObject>> representatives) {
		List<Object> values;
		if (row instanceof Object[] cells) {
			values = Arrays.asList(cells);
		} else {
			values = Collections.singletonList(row);
		}
		JpaRepresentativePlan spec = plan.representatives();
		if (spec == null) {
			return QueryResultRows.of(plan.rowAliases(), values);
		}
		// R1: the representatives are one more cell of the group's row, keyed by the very values
		// the group keys already occupy. A group whose window is empty keeps its row and gets an
		// empty list — never null, so a consumer needs no special case.
		List<Object> key = new ArrayList<>();
		for (String alias : spec.groupKeyAliases()) {
			int index = plan.rowAliases().indexOf(alias);
			key.add(index < 0 || index >= values.size() ? null : values.get(index));
		}
		List<String> aliases = new ArrayList<>(plan.rowAliases());
		List<Object> cells = new ArrayList<>(values);
		aliases.add(spec.alias());
		cells.add(representatives.getOrDefault(normaliseKey(key), List.of()));
		return QueryResultRows.of(aliases, cells);
	}

	/**
	 * Runs the windowed representative read and groups what comes back by group key
	 * (issues #214, #259).
	 * <p>
	 * Each row is the group key values followed by the representative, so the map is keyed by
	 * exactly what the group rows carry in their own key cells. Numbers are normalised, because
	 * the two queries can return the same key as different numeric types — a group key read as
	 * {@code Integer} in one and {@code Long} in the other would never match.
	 *
	 * @return representatives by group key; empty when the query asks for none
	 */
	private Map<List<Object>, List<EObject>> readRepresentatives(JpaQueryPlan plan, EntityManager em) {
		JpaRepresentativePlan spec = plan.representatives();
		if (spec == null) {
			return Map.of();
		}
		jakarta.persistence.Query query = em.createQuery(spec.jpql());
		spec.parameters().forEach(query::setParameter);
		int keyCount = spec.groupKeyAliases().size();
		Map<List<Object>, List<EObject>> byGroup = new LinkedHashMap<>();
		for (Object row : query.getResultList()) {
			Object[] cells = row instanceof Object[] array ? array : new Object[] { row };
			if (cells.length < keyCount + 1) {
				continue;
			}
			List<Object> key = new ArrayList<>();
			for (int index = 0; index < keyCount; index++) {
				key.add(cells[index]);
			}
			if (cells[keyCount] instanceof EObject representative) {
				byGroup.computeIfAbsent(normaliseKey(key), unused -> new ArrayList<>())
						.add(representative);
			}
		}
		return byGroup;
	}

	/** Numbers compare by value, so the two reads agree on a key whatever width they used. */
	private static List<Object> normaliseKey(List<Object> key) {
		List<Object> normalised = new ArrayList<>(key.size());
		for (Object value : key) {
			normalised.add(value instanceof Number number ? number.toString() : value);
		}
		return normalised;
	}

	@Override
	public Stream<EObject> stream() throws IOException {
		return stream(null);
	}

	/**
	 * Streams all entities of this resource's type through an EclipseLink
	 * {@link ScrollableCursor} — rows are materialised one by one from an open JDBC
	 * result set instead of loading the full result list. The underlying cursor and
	 * {@link EntityManager} stay open until the returned stream is closed.
	 */
	@Override
	public Stream<EObject> stream(Map<?, ?> options) throws IOException {
		String entityName = getEntityName();
		if (isNull(entityName)) {
			return Stream.empty();
		}
		// The lease (and its EntityManager) stay open until the returned stream is closed;
		// both are released in onClose / the failure paths.
		Lease lease = leaseChecked();
		ClassDescriptor descriptor;
		try {
			descriptor = getDescriptor(entityName);
		} catch (RuntimeException e) {
			lease.close();
			throw new IOException("Failed to open stream on entity '" + entityName + "'", e);
		}
		if (isNull(descriptor)) {
			lease.close();
			return Stream.empty();
		}
		String validatedAlias = descriptor.getAlias();
		EntityManager em = lease.createEntityManager();
		try {
			TypedQuery<?> query = em.createQuery(
					"SELECT e FROM " + validatedAlias + " e", descriptor.getJavaClass());
			query.setHint(QueryHints.SCROLLABLE_CURSOR, HintValues.TRUE);
			int pageSize = Options.getPageSize(options);
			if (pageSize > 0) {
				query.setHint(QueryHints.JDBC_FETCH_SIZE, pageSize);
			}
			ScrollableCursor cursor = (ScrollableCursor) query.unwrap(JpaQuery.class).getResultCursor();
			Spliterator<Object> rows = Spliterators.spliteratorUnknownSize(new Iterator<Object>() {
				@Override
				public boolean hasNext() {
					return cursor.hasNext();
				}

				@Override
				public Object next() {
					return cursor.next();
				}
			}, Spliterator.ORDERED | Spliterator.NONNULL);
			return StreamSupport.stream(rows, false)
					.filter(EObject.class::isInstance)
					.map(EObject.class::cast)
					.onClose(() -> {
						cursor.close();
						em.close();
						lease.close();
					});
		} catch (RuntimeException e) {
			em.close();
			lease.close();
			throw new IOException("Failed to open stream on entity '" + entityName + "'", e);
		}
	}

	@Override
	public long count() throws IOException {
		return count(null);
	}

	@Override
	public long count(Map<?, ?> options) throws IOException {
		String entityName = getEntityName();
		if (isNull(entityName)) {
			getWarnings().add(PersistenceDiagnostic.warning(DIAGNOSTIC_SOURCE, 
					"Resource URI has no entity segment — count is 0", getURI()));
			return 0;
		}
		try (Lease lease = leaseChecked()) {
			ClassDescriptor descriptor = getDescriptor(entityName);
			if (isNull(descriptor)) {
				getWarnings().add(PersistenceDiagnostic.warning(DIAGNOSTIC_SOURCE, 
						"No descriptor for entity '" + entityName + "' — count is 0", getURI()));
				return 0;
			}
			// Use the validated alias from the descriptor to prevent JPQL injection
			String validatedAlias = descriptor.getAlias();
			try (EntityManager em = lease.createEntityManager()) {
				return em.createQuery("SELECT COUNT(e) FROM " + validatedAlias + " e", Long.class)
						.getSingleResult();
			} catch (RuntimeException e) {
				getErrors().add(PersistenceDiagnostic.error(DIAGNOSTIC_SOURCE, 
						"Failed to count entity '" + entityName + "': " + e.getMessage(), getURI(), e));
				throw new IOException("Failed to count entity '" + entityName + "' in " + getURI(), e);
			}
		}
	}

	@Override
	public boolean exist() throws IOException {
		return exist(null);
	}

	@Override
	public boolean exist(Map<?, ?> options) throws IOException {
		return count(options) > 0;
	}

	@Override
	public void updateDefaultOptions(Map<Object, Object> options, ActionType... types) {
		// No-op for initial implementation
	}

	@Override
	public void close() throws Exception {
		unload();
	}

	/**
	 * Extracts the entity name from the resource URI.
	 * For {@code jpa://puName/EntityName}, returns "EntityName".
	 */
	private String getEntityName() {
		URI uri = getURI();
		if (isNull(uri) || uri.segmentCount() == 0) {
			return null;
		}
		return uri.lastSegment();
	}

	/**
	 * Returns the EclipseLink Server session, or null if the unit is not EclipseLink-backed.
	 * A short lease keeps the factory alive for the lookup. Callers must already hold their
	 * own operation lease (see {@link #leaseChecked()}) so an unavailable unit surfaces
	 * there with a diagnostic, not here.
	 */
	private Server getServer() {
		try (Lease lease = unit.lease()) {
			return serverOf(lease);
		}
	}

	/** Null-safe server-session lookup on an existing lease (non-EclipseLink → null). */
	private static Server serverOf(Lease lease) {
		try {
			return lease.getServerSession();
		} catch (IllegalArgumentException e) {
			return null;
		}
	}

	/**
	 * Finds the EclipseLink descriptor for the given entity name.
	 */
	ClassDescriptor getDescriptor(String entityName) {
		if (isNull(entityName)) {
			return null;
		}
		Server server = getServer();
		return nonNull(server) ? server.getDescriptorForAlias(entityName) : null;
	}

	/**
	 * Converts an EObject to a managed EclipseLink entity if necessary.
	 * If the object is already of the correct dynamic class (i.e. EclipseLink knows its Java class),
	 * it is returned as-is. Otherwise, a new entity is created via the descriptor's instantiation
	 * policy and all features are copied from the source using {@link ECopier}.
	 * This enables persisting plain {@code DynamicEObjectImpl} objects loaded from XMI or
	 * created outside EclipseLink.
	 */
	private EObject toManagedEntity(EObject source, Server server,
			Function<EObject, EObject> entityFactory) {
		// Fast path: EclipseLink already knows this object's class — as the class of ITS type
		ClassDescriptor descriptor = descriptorOfInstance(server, source);
		if (nonNull(descriptor)) {
			return source;
		}
		// Slow path: look up by EClass alias and convert
		descriptor = server.getDescriptorForAlias(source.eClass().getName());
		if (isNull(descriptor)) {
			String msg = "No descriptor found for EClass '" + source.eClass().getName()
					+ "' — passing object as-is";
			LOG.log(Level.WARNING, msg);
			getWarnings().add(PersistenceDiagnostic.warning(DIAGNOSTIC_SOURCE, msg, getURI()));
			return source;
		}
		EObject target = EDynamicHelper.createInstance(descriptor);
		ECopier copier = new ECopier(target, null);
		copier.setCopyContainments(true);
		copier.setCopyFunction(entityFactory);
		EObject result = copier.copy(source);
		copier.copyReferences();
		return result;
	}

	/**
	 * Converts a keyed-access fragment to the {@code em.find} key: the typed scalar for
	 * single-id descriptors, an {@code Object[]} in primary-key-field order for the
	 * composite {@code k1=v1,k2=v2} shape (issue #109 — the descriptor's PK fields are
	 * collected in id-attribute declaration order by the {@code IdConfigurator}, so the
	 * canonical fragment order and the key order coincide; EclipseLink's
	 * {@code DynamicIdentityPolicy} accepts {@code Object[]} for multi-PK descriptors).
	 */
	private static Object convertId(String idValue, ClassDescriptor descriptor) {
		EClass eClass = eClassOf(descriptor);
		boolean composite = nonNull(eClass) && CompositeIds.isComposite(eClass);
		if (composite) {
			if (!CompositeIds.isCompositeFragment(idValue)) {
				throw new IllegalArgumentException("Type '" + eClass.getName()
						+ "' has a composite id — the keyed-access fragment is k1=v1,k2=v2 (issue #109), got '"
						+ idValue + "'");
			}
			List<String> parts = CompositeIds.parse(eClass, idValue);
			List<org.eclipse.persistence.internal.helper.DatabaseField> pkFields = descriptor.getPrimaryKeyFields();
			Object[] key = new Object[parts.size()];
			for (int i = 0; i < parts.size(); i++) {
				key[i] = convertScalar(parts.get(i), i < pkFields.size() ? pkFields.get(i).getType() : null);
			}
			return key;
		}
		Class<?> pkType = descriptor.getPrimaryKeyFields().stream()
				.findFirst()
				.map(field -> field.getType())
				.orElse(null);
		return convertScalar(idValue, pkType);
	}

	private static Object convertScalar(String idValue, Class<?> pkType) {
		if (isNull(pkType)) {
			return idValue;
		}
		if (Integer.class.isAssignableFrom(pkType) || int.class.equals(pkType)) {
			return Integer.valueOf(idValue);
		}
		if (Long.class.isAssignableFrom(pkType) || long.class.equals(pkType)) {
			return Long.valueOf(idValue);
		}
		// Default: return as String (UUID, etc.)
		return idValue;
	}

	/** The EClass behind a fennec dynamic descriptor ({@code EDynamicType} property). */
	private static EClass eClassOf(ClassDescriptor descriptor) {
		return descriptor.getProperty(DynamicType.DESCRIPTOR_PROPERTY) instanceof EDynamicType dynamicType
				? dynamicType.getEClass()
				: null;
	}
}
