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
package org.eclipse.fennec.persistence.test;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.eclipse.emf.common.util.EList;
import org.eclipse.emf.ecore.EAnnotation;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.fennec.persistence.orm.EntityMapper;
import org.eclipse.persistence.descriptors.ClassDescriptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import jakarta.persistence.EntityManager;

/**
 * A many-valued feature declared on a subclass of a hierarchy (issue #437): the collection
 * table of an attribute, and the foreign key of a contained reference's target, refer to the
 * key the hierarchy's root declares. Both used to stop the unit from starting — the subclass
 * has no id of its own, and neither the mapping nor the descriptor looked further up.
 * <p>
 * The TABLE_PER_CLASS containment cases cover a defect of their own, found on the way: the
 * order column of an ordered containment never reached the DDL when its owner belongs to such
 * a hierarchy, on the root as well as on a subclass.
 */
class NonOsgiManyValuedOnSubclassTest extends NonOsgiPersistenceTestBase {

	private static final String PERSISTENCE_SOURCE = "https://eclipse.org/fennec/persistence";

	private boolean strict;

	private EPackage pkg;
	private EClass base;
	private EClass sub;
	private EClass sibling;
	private EClass other;

	@AfterEach
	void tearDown() {
		if (emf != null) {
			emf.close();
		}
	}

	@Override
	protected void configureMapper(EntityMapper mapper) {
		mapper.setStrict(strict);
	}

	@ParameterizedTest(name = "{0}, strict={1}")
	@CsvSource({ "SINGLE_TABLE,false", "SINGLE_TABLE,true", "JOINED,false", "JOINED,true",
			"TABLE_PER_CLASS,false", "TABLE_PER_CLASS,true" })
	void manyValuedAttributeOnSubclassRoundTrips(String strategy, boolean strict) {
		this.strict = strict;
		createModel(strategy);
		addAttribute(sub, "tags", -1);
		bootstrapPersistence("many-attr", List.of(base, sub, sibling, other));

		EObject object = newInstance(sub, "s1");
		values(object, "tags").addAll(List.of("a", "b"));
		persist(object);

		EObject found = find(sub, "s1");
		assertThat(values(found, "tags")).containsExactlyInAnyOrder("a", "b");
		// through the root, too: the collection belongs to the row whichever class reads it
		assertThat(values(find(base, "s1"), "tags")).containsExactlyInAnyOrder("a", "b");
	}

	@ParameterizedTest(name = "{0}, strict={1}")
	@CsvSource({ "SINGLE_TABLE,false", "SINGLE_TABLE,true", "JOINED,false", "JOINED,true",
			"TABLE_PER_CLASS,false", "TABLE_PER_CLASS,true" })
	void manyValuedContainmentOnSubclassRoundTrips(String strategy, boolean strict) {
		this.strict = strict;
		createModel(strategy);
		addContainment(sub, "inner", other);
		bootstrapPersistence("many-ref", List.of(base, sub, sibling, other));

		EObject object = newInstance(sub, "s1");
		values(object, "inner").addAll(List.of(newInstance(other, "o1"), newInstance(other, "o2")));
		persist(object);

		assertThat(ids(values(find(sub, "s1"), "inner"))).containsExactly("o1", "o2");
		assertThat(ids(values(find(base, "s1"), "inner"))).containsExactly("o1", "o2");
	}

	@ParameterizedTest(name = "{0}, strict={1}")
	@CsvSource({ "SINGLE_TABLE,false", "SINGLE_TABLE,true", "JOINED,false", "JOINED,true",
			"TABLE_PER_CLASS,false", "TABLE_PER_CLASS,true" })
	void manyValuedContainmentOfASiblingSubclassRoundTrips(String strategy, boolean strict) {
		this.strict = strict;
		createModel(strategy);
		addContainment(sub, "inner", sibling);
		bootstrapPersistence("many-sibling", List.of(base, sub, sibling, other));

		EObject object = newInstance(sub, "s1");
		values(object, "inner").addAll(List.of(newInstance(sibling, "x1"), newInstance(sibling, "x2")));
		persist(object);

		assertThat(ids(values(find(sub, "s1"), "inner"))).containsExactly("x1", "x2");
	}

	@ParameterizedTest(name = "strict={0}")
	@CsvSource({ "false", "true" })
	void orderedContainmentOnATablePerClassRootRoundTrips(boolean strict) {
		this.strict = strict;
		createModel("TABLE_PER_CLASS");
		addContainment(base, "inner", other);
		bootstrapPersistence("many-tpc-root", List.of(base, sub, sibling, other));

		EObject object = newInstance(sub, "s1");
		values(object, "inner").addAll(List.of(newInstance(other, "o2"), newInstance(other, "o1")));
		persist(object);

		assertThat(ids(values(find(sub, "s1"), "inner"))).containsExactly("o2", "o1");
	}

	// ── model ────────────────────────────────────────────────────────────

	private void createModel(String strategy) {
		pkg = EcoreFactory.eINSTANCE.createEPackage();
		pkg.setName("subclassmany");
		pkg.setNsPrefix("subclassmany");
		pkg.setNsURI("https://eclipse.org/fennec/test/subclassmany/" + strategy);
		base = createClass("Base");
		addAttribute(base, "id", 1).setID(true);
		EAnnotation annotation = EcoreFactory.eINSTANCE.createEAnnotation();
		annotation.setSource(PERSISTENCE_SOURCE);
		annotation.getDetails().put("inheritance", strategy);
		base.getEAnnotations().add(annotation);
		sub = createClass("Sub");
		sub.getESuperTypes().add(base);
		addAttribute(sub, "label", 1);
		sibling = createClass("Sibling");
		sibling.getESuperTypes().add(base);
		other = createClass("Other");
		addAttribute(other, "id", 1).setID(true);
		if (rs == null) {
			rs = initResourceSet();
		}
		rs.getPackageRegistry().put(pkg.getNsURI(), pkg);
	}

	private EClass createClass(String name) {
		EClass eClass = EcoreFactory.eINSTANCE.createEClass();
		eClass.setName(name);
		pkg.getEClassifiers().add(eClass);
		return eClass;
	}

	private static EAttribute addAttribute(EClass owner, String name, int upperBound) {
		EAttribute attribute = EcoreFactory.eINSTANCE.createEAttribute();
		attribute.setName(name);
		attribute.setEType(EcorePackage.Literals.ESTRING);
		attribute.setUpperBound(upperBound);
		owner.getEStructuralFeatures().add(attribute);
		return attribute;
	}

	private static EReference addContainment(EClass owner, String name, EClass type) {
		EReference reference = EcoreFactory.eINSTANCE.createEReference();
		reference.setName(name);
		reference.setEType(type);
		reference.setUpperBound(-1);
		reference.setContainment(true);
		owner.getEStructuralFeatures().add(reference);
		return reference;
	}

	// ── persistence ──────────────────────────────────────────────────────

	private EObject newInstance(EClass eClass, String id) {
		ClassDescriptor descriptor = serverSession.getDescriptorForAlias(eClass.getName());
		EObject object = (EObject) descriptor.getInstantiationPolicy().buildNewInstance();
		object.eSet(eClass.getEStructuralFeature("id"), id);
		return object;
	}

	private void persist(EObject object) {
		try (EntityManager em = emf.createEntityManager()) {
			em.getTransaction().begin();
			em.persist(object);
			em.getTransaction().commit();
		}
		emf.getCache().evictAll();
	}

	private EObject find(EClass eClass, String id) {
		ClassDescriptor descriptor = serverSession.getDescriptorForAlias(eClass.getName());
		try (EntityManager em = emf.createEntityManager()) {
			EObject found = (EObject) em.find(descriptor.getJavaClass(), id);
			assertThat(found).as("%s %s", eClass.getName(), id).isNotNull();
			// touch the collections while the entity manager is open
			found.eClass().getEAllStructuralFeatures().stream()
					.filter(f -> f.isMany())
					.forEach(f -> ((EList<?>) found.eGet(f)).size());
			return found;
		}
	}

	@SuppressWarnings("unchecked")
	private static EList<Object> values(EObject object, String feature) {
		return (EList<Object>) object.eGet(object.eClass().getEStructuralFeature(feature));
	}

	private static List<String> ids(List<Object> objects) {
		return objects.stream()
				.map(EObject.class::cast)
				.map(o -> (String) o.eGet(o.eClass().getEStructuralFeature("id")))
				.toList();
	}
}
