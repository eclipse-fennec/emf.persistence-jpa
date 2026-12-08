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
 * A class with two single-valued references to the same target (issue #438): in a non-strict
 * mapping both derived the foreign key column {@code <TARGET>_<ID>} and the unit failed to
 * start on two writable mappings for one field. Each reference keeps its own value now.
 */
class NonOsgiTwoReferencesToOneTargetTest extends NonOsgiPersistenceTestBase {

	private boolean strict;

	private EPackage pkg;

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

	/** first, second: the reference names; containment: of the first; targetId: the target has an id attribute */
	@ParameterizedTest(name = "{0}/{1}, containment={2}, targetId={3}, strict={4}")
	@CsvSource({
			"source,target,false,true,false",
			"source,target,false,true,true",
			"source,target,true,true,false",
			"source,target,false,false,false",
			// reserved words, as UpdateProposal.from/to of the compliance models
			"from,to,false,true,false" })
	void bothReferencesKeepTheirOwnValue(String first, String second, boolean containment, boolean targetId,
			boolean strict) {
		this.strict = strict;
		createPackage(first + second + containment + targetId);
		EClass ref = createClass("Ref", targetId);
		addAttribute(ref, "label");
		EClass walk = createClass("Walk", true);
		addReference(walk, first, ref, containment);
		addReference(walk, second, ref, false);
		bootstrapPersistence("two-refs", List.of(walk, ref));

		EObject a = newInstance(ref, targetId ? "a" : null, "A");
		EObject b = newInstance(ref, targetId ? "b" : null, "B");
		EObject w = newInstance(walk, "w1", null);
		w.eSet(walk.getEStructuralFeature(first), a);
		w.eSet(walk.getEStructuralFeature(second), b);
		try (EntityManager em = emf.createEntityManager()) {
			em.getTransaction().begin();
			em.persist(b);
			if (!containment) {
				em.persist(a);
			}
			em.persist(w);
			em.getTransaction().commit();
		}
		emf.getCache().evictAll();

		// through the resource: a plain reference comes back as a proxy only a resource set resolves
		EObject found = findViaResource("Walk", "w1");
		assertThat(label(found, first)).isEqualTo("A");
		assertThat(label(found, second)).isEqualTo("B");
	}

	@ParameterizedTest(name = "{0}")
	@CsvSource({ "SINGLE_TABLE", "JOINED", "TABLE_PER_CLASS" })
	void aSubclassReferenceBesideAnInheritedOneKeepsItsOwnValue(String strategy) {
		createPackage("inherited" + strategy);
		EClass ref = createClass("Ref", true);
		addAttribute(ref, "label");
		EClass base = createClass("Base", true);
		var annotation = EcoreFactory.eINSTANCE.createEAnnotation();
		annotation.setSource("https://eclipse.org/fennec/persistence");
		annotation.getDetails().put("inheritance", strategy);
		base.getEAnnotations().add(annotation);
		addReference(base, "source", ref, false);
		EClass sub = createClass("Sub", false);
		sub.getESuperTypes().add(base);
		addReference(sub, "target", ref, false);
		bootstrapPersistence("two-refs-inherited", List.of(base, sub, ref));

		EObject a = newInstance(ref, "a", "A");
		EObject b = newInstance(ref, "b", "B");
		EObject s = newInstance(sub, "s1", null);
		s.eSet(base.getEStructuralFeature("source"), a);
		s.eSet(sub.getEStructuralFeature("target"), b);
		try (EntityManager em = emf.createEntityManager()) {
			em.getTransaction().begin();
			em.persist(a);
			em.persist(b);
			em.persist(s);
			em.getTransaction().commit();
		}
		emf.getCache().evictAll();

		EObject found = findViaResource("Sub", "s1");
		assertThat(label(found, "source")).isEqualTo("A");
		assertThat(label(found, "target")).isEqualTo("B");
	}

	/**
	 * Two many-valued containments of one target shared the owner column in the target's table:
	 * the unit started, and the lists came back wrong.
	 */
	@ParameterizedTest(name = "strict={0}")
	@CsvSource({ "false", "true" })
	@SuppressWarnings("unchecked")
	void twoManyValuedContainmentsKeepTheirOwnElements(boolean strict) {
		this.strict = strict;
		createPackage("many" + strict);
		EClass ref = createClass("Ref", true);
		addAttribute(ref, "label");
		EClass walk = createClass("Walk", true);
		addReference(walk, "xs", ref, true).setUpperBound(-1);
		addReference(walk, "ys", ref, true).setUpperBound(-1);
		bootstrapPersistence("two-containments", List.of(walk, ref));

		EObject w = newInstance(walk, "w1", null);
		((List<Object>) w.eGet(walk.getEStructuralFeature("xs")))
				.addAll(List.of(newInstance(ref, "x1", "X1"), newInstance(ref, "x2", "X2")));
		((List<Object>) w.eGet(walk.getEStructuralFeature("ys"))).add(newInstance(ref, "y1", "Y1"));
		try (EntityManager em = emf.createEntityManager()) {
			em.getTransaction().begin();
			em.persist(w);
			em.getTransaction().commit();
		}
		emf.getCache().evictAll();

		EObject found = findViaResource("Walk", "w1");
		assertThat(labels(found, "xs")).containsExactly("X1", "X2");
		assertThat(labels(found, "ys")).containsExactly("Y1");
	}

	@SuppressWarnings("unchecked")
	private static List<Object> labels(EObject owner, String reference) {
		return ((List<EObject>) owner.eGet(owner.eClass().getEStructuralFeature(reference))).stream()
				.map(o -> o.eGet(o.eClass().getEStructuralFeature("label")))
				.toList();
	}

	private static Object label(EObject owner, String reference) {
		EObject value = (EObject) owner.eGet(owner.eClass().getEStructuralFeature(reference));
		assertThat(value).as(reference).isNotNull();
		return value.eGet(value.eClass().getEStructuralFeature("label"));
	}

	private EObject newInstance(EClass eClass, String id, String label) {
		ClassDescriptor descriptor = serverSession.getDescriptorForAlias(eClass.getName());
		EObject object = (EObject) descriptor.getInstantiationPolicy().buildNewInstance();
		if (id != null) {
			object.eSet(eClass.getEStructuralFeature("id"), id);
		}
		if (label != null) {
			object.eSet(eClass.getEStructuralFeature("label"), label);
		}
		return object;
	}

	private void createPackage(String name) {
		pkg = EcoreFactory.eINSTANCE.createEPackage();
		pkg.setName("tworefs");
		pkg.setNsPrefix("tworefs");
		pkg.setNsURI("https://eclipse.org/fennec/test/tworefs/" + name);
		if (rs == null) {
			rs = initResourceSet();
		}
		rs.getPackageRegistry().put(pkg.getNsURI(), pkg);
	}

	private EClass createClass(String name, boolean withId) {
		EClass eClass = EcoreFactory.eINSTANCE.createEClass();
		eClass.setName(name);
		pkg.getEClassifiers().add(eClass);
		if (withId) {
			addAttribute(eClass, "id").setID(true);
		}
		return eClass;
	}

	private static EAttribute addAttribute(EClass owner, String name) {
		EAttribute attribute = EcoreFactory.eINSTANCE.createEAttribute();
		attribute.setName(name);
		attribute.setEType(EcorePackage.Literals.ESTRING);
		owner.getEStructuralFeatures().add(attribute);
		return attribute;
	}

	private static EReference addReference(EClass owner, String name, EClass type, boolean containment) {
		EReference reference = EcoreFactory.eINSTANCE.createEReference();
		reference.setName(name);
		reference.setEType(type);
		reference.setContainment(containment);
		owner.getEStructuralFeatures().add(reference);
		return reference;
	}
}
