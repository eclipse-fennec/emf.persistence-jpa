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
package org.eclipse.fennec.persistence.orm.processor;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.eclipse.emf.common.util.Diagnostic;
import org.eclipse.emf.ecore.EAnnotation;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.emf.ecore.EcoreFactory;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.fennec.persistence.Keywords;
import org.eclipse.fennec.persistence.eorm.Entity;
import org.eclipse.fennec.persistence.eorm.JoinColumn;
import org.eclipse.fennec.persistence.eorm.OneToOne;
import org.eclipse.fennec.persistence.helper.ReservedWords;
import org.eclipse.fennec.persistence.helper.ReservedWords.Kind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Two single-valued references of one class to the same target each get a foreign key column
 * of their own (issue #438).
 */
class ReferenceColumnSeparatorTest {

	private EPackage testPackage;

	@BeforeEach
	void setUp() {
		testPackage = EcoreFactory.eINSTANCE.createEPackage();
		testPackage.setName("testpkg");
		testPackage.setNsURI("http://test/separator");
		testPackage.setNsPrefix("test");
	}

	@Test
	void twoReferencesToOneTargetAreNamedAfterTheirFeature() {
		EClass ref = createClass("Ref", true);
		EClass walk = createClass("Walk", true);
		addReference(walk, "source", ref, false);
		addReference(walk, "target", ref, false);

		MappingProcessor processor = MappingProcessor.create(List.of(walk, ref));
		processor.process();

		Entity entity = entity(processor, "Walk");
		assertThat(column(entity, "source")).isEqualTo("source");
		assertThat(column(entity, "target")).isEqualTo("target");
		assertThat(oneToOne(entity, "source").getForeignKey().getName()).isEqualTo("source");
		assertThat(oneToOne(entity, "target").getForeignKey().getName()).isEqualTo("target");
		assertThat(processor.getDiagnostics())
				.filteredOn(d -> d.getSeverity() == Diagnostic.INFO && d.getMessage().contains("REF_ID"))
				.extracting(Diagnostic::getMessage)
				.hasSize(2)
				.anySatisfy(m -> assertThat(m).contains("Walk.source"))
				.anySatisfy(m -> assertThat(m).contains("Walk.target"));
	}

	@Test
	void aReferenceThatCollidesWithNothingKeepsItsDerivedName() {
		EClass ref = createClass("Ref", true);
		EClass other = createClass("Other", true);
		EClass walk = createClass("Walk", true);
		addReference(walk, "source", ref, false);
		addReference(walk, "other", other, false);

		MappingProcessor processor = MappingProcessor.create(List.of(walk, ref, other));
		processor.process();

		Entity entity = entity(processor, "Walk");
		assertThat(column(entity, "source")).isEqualTo("REF_ID");
		assertThat(column(entity, "other")).isEqualTo("OTHER_ID");
	}

	@Test
	void containmentAndPlainReferenceAreSeparatedToo() {
		EClass ref = createClass("Ref", true);
		EClass walk = createClass("Walk", true);
		addReference(walk, "owned", ref, true);
		addReference(walk, "linked", ref, false);

		MappingProcessor processor = MappingProcessor.create(List.of(walk, ref));
		processor.process();

		Entity entity = entity(processor, "Walk");
		assertThat(column(entity, "owned")).isEqualTo("owned");
		assertThat(column(entity, "linked")).isEqualTo("linked");
	}

	@Test
	void aTargetWithoutIdIsSeparatedToo() {
		EClass ref = createClass("Ref", false);
		EClass walk = createClass("Walk", true);
		addReference(walk, "source", ref, false);
		addReference(walk, "target", ref, false);

		MappingProcessor processor = MappingProcessor.create(List.of(walk, ref));
		processor.process();

		Entity entity = entity(processor, "Walk");
		assertThat(column(entity, "source")).isEqualTo("source");
		assertThat(column(entity, "target")).isEqualTo("target");
	}

	@Test
	void aReservedFeatureNameIsEscaped() {
		EClass ref = createClass("Ref", true);
		EClass proposal = createClass("Proposal", true);
		addReference(proposal, "from", ref, false);
		addReference(proposal, "to", ref, false);

		MappingProcessor processor = MappingProcessor.create(List.of(proposal, ref));
		processor.process();

		Entity entity = entity(processor, "Proposal");
		assertThat(column(entity, "from")).isEqualTo(ReservedWords.escape("from", Kind.COLUMN)).isNotEqualTo("from");
		assertThat(column(entity, "to")).isEqualTo(ReservedWords.escape("to", Kind.COLUMN));
	}

	@Test
	void anInheritedReferenceKeepsItsNameAndTheSubclassGivesWay() {
		EClass ref = createClass("Ref", true);
		EClass base = createClass("Base", true);
		addReference(base, "source", ref, false);
		EClass sub = createClass("Sub", false);
		sub.getESuperTypes().add(base);
		addReference(sub, "target", ref, false);

		MappingProcessor processor = MappingProcessor.create(List.of(base, sub, ref));
		processor.process();

		assertThat(column(entity(processor, "Base"), "source")).isEqualTo("REF_ID");
		assertThat(column(entity(processor, "Sub"), "target")).isEqualTo("target");
	}

	@Test
	void aTablePerClassChildNamesItsCopyAsTheParentDoes() {
		EClass ref = createClass("Ref", true);
		EClass base = createClass("Base", true);
		EAnnotation annotation = EcoreFactory.eINSTANCE.createEAnnotation();
		annotation.setSource(Keywords.PERSISTENCE_ANNOTATION_SOURCE);
		annotation.getDetails().put("inheritance", "TABLE_PER_CLASS");
		base.getEAnnotations().add(annotation);
		addReference(base, "source", ref, false);
		addReference(base, "target", ref, false);
		EClass sub = createClass("Sub", false);
		sub.getESuperTypes().add(base);

		MappingProcessor processor = MappingProcessor.create(List.of(base, sub, ref));
		processor.process();

		for (String name : List.of("Base", "Sub")) {
			assertThat(column(entity(processor, name), "source")).as(name).isEqualTo("source");
			assertThat(column(entity(processor, name), "target")).as(name).isEqualTo("target");
		}
	}

	@Test
	void aStrictMappingIsLeftAlone() {
		EClass ref = createClass("Ref", true);
		EClass walk = createClass("Walk", true);
		addReference(walk, "source", ref, false);
		addReference(walk, "target", ref, false);

		MappingProcessor processor = MappingProcessor.createStrict(List.of(walk, ref));
		processor.process();

		Entity entity = entity(processor, "Walk");
		assertThat(column(entity, "source")).isEqualTo("source");
		assertThat(column(entity, "target")).isEqualTo("target");
		assertThat(processor.getDiagnostics()).noneMatch(d -> d.getMessage().contains("shares the derived"));
	}

	private static String column(Entity entity, String reference) {
		return oneToOne(entity, reference).getJoinColumn().stream().map(JoinColumn::getName).findFirst().orElseThrow();
	}

	private static OneToOne oneToOne(Entity entity, String reference) {
		return entity.getAttributes().getOneToOne().stream()
				.filter(o -> reference.equals(o.getName()))
				.findFirst()
				.orElseThrow(() -> new AssertionError("No one-to-one " + reference + " in " + entity.getName()));
	}

	private static Entity entity(MappingProcessor processor, String name) {
		return processor.getTarget().getEntity().stream()
				.filter(e -> name.equals(e.getName()))
				.findFirst()
				.orElseThrow(() -> new AssertionError("Entity not found: " + name));
	}

	private EClass createClass(String name, boolean withId) {
		EClass eClass = EcoreFactory.eINSTANCE.createEClass();
		eClass.setName(name);
		testPackage.getEClassifiers().add(eClass);
		if (withId) {
			EAttribute id = EcoreFactory.eINSTANCE.createEAttribute();
			id.setName("id");
			id.setEType(EcorePackage.Literals.ESTRING);
			id.setID(true);
			eClass.getEStructuralFeatures().add(id);
		}
		return eClass;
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
