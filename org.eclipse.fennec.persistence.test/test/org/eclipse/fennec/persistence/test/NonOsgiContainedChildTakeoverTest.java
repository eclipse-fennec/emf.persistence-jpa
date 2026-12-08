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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;

import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.emf.ecore.resource.Resource;
import org.eclipse.emf.ecore.resource.ResourceSet;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A contained child with the id of a child stored under another parent (issue #440): the save
 * used to hand the stored row to the new parent, and the first parent lost its child without an
 * error. It is refused now — unless the caller moved the child, which stays a move.
 */
class NonOsgiContainedChildTakeoverTest extends NonOsgiPersistenceTestBase {

	private EClass report;
	private EClass item;
	private EReference items;
	private EReference summary;

	@BeforeEach
	void setUp() {
		EPackage pkg = EcoreFactory.eINSTANCE.createEPackage();
		pkg.setName("takeover");
		pkg.setNsPrefix("takeover");
		pkg.setNsURI("https://eclipse.org/fennec/test/takeover");
		item = createClass(pkg, "Item");
		addAttribute(item, "text");
		report = createClass(pkg, "Report");
		items = addContainment(report, "items", -1);
		summary = addContainment(report, "summary", 1);
		rs = initResourceSet();
		rs.getPackageRegistry().put(pkg.getNsURI(), pkg);
		bootstrapPersistence("takeover", List.of(report, item));
	}

	@AfterEach
	void tearDown() {
		if (emf != null) {
			emf.close();
		}
	}

	@Test
	void aChildWithAStoredIdOfAnotherParentIsRefused() throws Exception {
		save(newJpaResourceSet(), report("r1", item("a", "of r1")));

		EObject r2 = report("r2", item("a", "of r2"));
		assertThatThrownBy(() -> save(newJpaResourceSet(), r2))
				.isInstanceOf(IOException.class)
				.rootCause()
				.hasMessageContaining("Item 'a'")
				.hasMessageContaining("Report 'r1'")
				.hasMessageContaining("Report 'r2'");

		// nothing changed hands, nothing of the refused save is stored
		List<EObject> stored = loadReports(newJpaResourceSet());
		assertThat(stored).extracting(EcoreUtil::getID).containsExactly("r1");
		assertThat(texts(stored.get(0))).containsExactly("of r1");
	}

	@Test
	void anotherObjectWithTheIdIsRefusedWhileTheStoredParentStillHoldsIt() throws Exception {
		save(newJpaResourceSet(), report("r1", item("a", "of r1")));

		ResourceSet resourceSet = newJpaResourceSet();
		Resource resource = reports(resourceSet);
		resource.load(null);
		resource.getContents().add(report("r2", item("a", "of r2")));
		assertThatThrownBy(() -> resource.save(null))
				.isInstanceOf(IOException.class)
				.rootCause()
				.hasMessageContaining("still holds a child with that id");

		assertThat(texts(loadReports(newJpaResourceSet()).get(0))).containsExactly("of r1");
	}

	@Test
	void aSingleValuedContainedChildIsRefusedToo() throws Exception {
		EObject r1 = report("r1");
		r1.eSet(summary, item("s", "of r1"));
		save(newJpaResourceSet(), r1);

		EObject r2 = report("r2");
		r2.eSet(summary, item("s", "of r2"));
		assertThatThrownBy(() -> save(newJpaResourceSet(), r2))
				.isInstanceOf(IOException.class)
				.rootCause()
				.hasMessageContaining("Item 's'")
				.hasMessageContaining("Report 'r1'");

		EObject stored = loadReports(newJpaResourceSet()).get(0);
		assertThat(((EObject) stored.eGet(summary)).eGet(item.getEStructuralFeature("text"))).isEqualTo("of r1");
	}

	@Test
	@SuppressWarnings("unchecked")
	void movingAChildToAnotherParentStaysAMove() throws Exception {
		save(newJpaResourceSet(), report("r1", item("a", "of r1")), report("r2"));

		ResourceSet resourceSet = newJpaResourceSet();
		Resource resource = reports(resourceSet);
		resource.load(null);
		EObject r1 = byId(resource.getContents(), "r1");
		EObject r2 = byId(resource.getContents(), "r2");
		EObject a = ((List<EObject>) r1.eGet(items)).get(0);
		((List<EObject>) r2.eGet(items)).add(a);
		resource.save(null);

		List<EObject> stored = loadReports(newJpaResourceSet());
		assertThat(texts(byId(stored, "r1"))).isEmpty();
		assertThat(texts(byId(stored, "r2"))).containsExactly("of r1");
	}

	@Test
	void savingTheSameParentAgainFromAFreshResourceSetUpdatesItsChild() throws Exception {
		save(newJpaResourceSet(), report("r1", item("a", "first")));
		save(newJpaResourceSet(), report("r1", item("a", "second")));

		assertThat(texts(loadReports(newJpaResourceSet()).get(0))).containsExactly("second");
	}

	// ── helpers ──────────────────────────────────────────────────────────

	private Resource reports(ResourceSet resourceSet) {
		return resourceSet.createResource(URI.createURI("jpa://" + persistenceUnitName + "/Report"));
	}

	private void save(ResourceSet resourceSet, EObject... objects) throws IOException {
		Resource resource = reports(resourceSet);
		resource.getContents().addAll(List.of(objects));
		resource.save(null);
	}

	private List<EObject> loadReports(ResourceSet resourceSet) throws IOException {
		Resource resource = reports(resourceSet);
		resource.load(null);
		return List.copyOf(resource.getContents());
	}

	private static EObject byId(List<EObject> objects, String id) {
		return objects.stream().filter(o -> id.equals(EcoreUtil.getID(o))).findFirst().orElseThrow();
	}

	@SuppressWarnings("unchecked")
	private List<Object> texts(EObject owner) {
		return ((List<EObject>) owner.eGet(items)).stream()
				.map(i -> i.eGet(item.getEStructuralFeature("text")))
				.toList();
	}

	@SuppressWarnings("unchecked")
	private EObject report(String id, EObject... children) {
		EObject object = EcoreUtil.create(report);
		object.eSet(report.getEStructuralFeature("id"), id);
		((List<EObject>) object.eGet(items)).addAll(List.of(children));
		return object;
	}

	private EObject item(String id, String text) {
		EObject object = EcoreUtil.create(item);
		object.eSet(item.getEStructuralFeature("id"), id);
		object.eSet(item.getEStructuralFeature("text"), text);
		return object;
	}

	private static EClass createClass(EPackage pkg, String name) {
		EClass eClass = EcoreFactory.eINSTANCE.createEClass();
		eClass.setName(name);
		pkg.getEClassifiers().add(eClass);
		addAttribute(eClass, "id").setID(true);
		return eClass;
	}

	private static EAttribute addAttribute(EClass owner, String name) {
		EAttribute attribute = EcoreFactory.eINSTANCE.createEAttribute();
		attribute.setName(name);
		attribute.setEType(EcorePackage.Literals.ESTRING);
		owner.getEStructuralFeatures().add(attribute);
		return attribute;
	}

	private EReference addContainment(EClass owner, String name, int upperBound) {
		EReference reference = EcoreFactory.eINSTANCE.createEReference();
		reference.setName(name);
		reference.setEType(item);
		reference.setUpperBound(upperBound);
		reference.setContainment(true);
		owner.getEStructuralFeatures().add(reference);
		return reference;
	}
}
