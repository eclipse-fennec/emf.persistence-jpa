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

import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EReference;
import org.eclipse.fennec.persistence.eorm.BaseRef;
import org.eclipse.fennec.persistence.eorm.EFeatureObject;
import org.eclipse.fennec.persistence.eorm.Entity;
import org.eclipse.fennec.persistence.eorm.EntityMappings;
import org.eclipse.fennec.persistence.eorm.ForeignKey;
import org.eclipse.fennec.persistence.eorm.JoinColumn;
import org.eclipse.fennec.persistence.eorm.ManyToOne;
import org.eclipse.fennec.persistence.eorm.OneToOne;
import org.eclipse.fennec.persistence.helper.DatabaseAnnotations;
import org.eclipse.fennec.persistence.helper.ReservedWords;
import org.eclipse.fennec.persistence.helper.ReservedWords.Kind;
import org.eclipse.fennec.persistence.orm.MappingContext;
import org.eclipse.fennec.persistence.orm.helper.MappingHelper;

/**
 * Gives every single-valued reference a foreign key column of its own (issue #438).
 * <p>
 * A non-strict mapping derives the column from the target: {@code <TARGET>_<ID>}. Two
 * references of one class to the same target — {@code Walk.source} and {@code Walk.target} —
 * derived the same column, and the unit failed to start on two writable mappings for one field
 * ({@code EclipseLink-48}). Such references are named after their feature instead, as a strict
 * mapping names every reference; a reference that collides with nothing keeps its name, so no
 * mapping that started before changes.
 * <p>
 * The decision belongs to the feature, not to the entity: it is taken once, in the class that
 * declares the reference, against its siblings there and the references it inherits, and then
 * applied to every entity that maps the feature — a TABLE_PER_CLASS or mapped-superclass child
 * carries its own copy, and the copy has to name the column as the parent does. A reference
 * whose join columns the model declares is left alone, as is a strict mapping.
 */
final class ReferenceColumnSeparator {

	private final MappingContext context;

	/** The owning single-valued mappings of a reference, one per entity that carries it */
	private final Map<EReference, List<BaseRef>> mappings = new LinkedHashMap<>();

	/** The final column names of a reference, lower-cased */
	private final Map<EReference, List<String>> columns = new HashMap<>();

	ReferenceColumnSeparator(MappingContext context) {
		this.context = context;
	}

	void separate(EntityMappings entityMappings) {
		for (Entity entity : entityMappings.getEntity()) {
			if (isNull(entity.getAttributes())) {
				continue;
			}
			entity.getAttributes().getOneToOne().forEach(this::collect);
			entity.getAttributes().getManyToOne().forEach(this::collect);
		}
		// supertypes first: a class sees the final names of what it inherits
		List<EReference> references = new ArrayList<>(mappings.keySet());
		references.sort(Comparator.comparingInt(r -> r.getEContainingClass().getEAllSuperTypes().size()));
		Map<EClass, List<EReference>> declared = new LinkedHashMap<>();
		references.forEach(r -> declared.computeIfAbsent(r.getEContainingClass(), c -> new ArrayList<>()).add(r));
		declared.forEach(this::separate);
	}

	private void collect(BaseRef mapping) {
		if (mapping instanceof OneToOne oneToOne && nonNull(oneToOne.getMappedBy())) {
			return;
		}
		if (joinColumns(mapping).isEmpty()
				|| !(mapping.getAccessibleObject() instanceof EFeatureObject featureObject)
				|| !(featureObject.getFeature() instanceof EReference reference)
				|| !DatabaseAnnotations.joinColumns(reference).isEmpty()) {
			return;
		}
		mappings.computeIfAbsent(reference, r -> new ArrayList<>()).add(mapping);
		columns.putIfAbsent(reference, names(joinColumns(mapping)));
	}

	private void separate(EClass eClass, List<EReference> declared) {
		Map<String, Integer> uses = new HashMap<>();
		for (EClass superType : eClass.getEAllSuperTypes()) {
			for (EReference inherited : superType.getEReferences()) {
				columns.getOrDefault(inherited, List.of()).forEach(name -> uses.merge(name, 1, Integer::sum));
			}
		}
		declared.forEach(r -> columns.get(r).forEach(name -> uses.merge(name, 1, Integer::sum)));
		for (EReference reference : declared) {
			if (columns.get(reference).stream().anyMatch(name -> uses.get(name) > 1)) {
				rename(reference);
			}
		}
	}

	private void rename(EReference reference) {
		String featureColumn = MappingHelper.getColumnName(reference, context.isUseNamesFromExtendedMetaData());
		List<String> renamed = List.of();
		for (BaseRef mapping : mappings.get(reference)) {
			List<JoinColumn> joinColumns = joinColumns(mapping);
			String formerKey = joinColumns.get(0).getName();
			for (JoinColumn joinColumn : joinColumns) {
				// as a strict mapping names it: the feature, and the key column where there are several
				String name = joinColumns.size() == 1 ? featureColumn
						: featureColumn + "_" + referencedColumn(joinColumn);
				joinColumn.setName(ReservedWords.escape(name, Kind.COLUMN));
			}
			ForeignKey foreignKey = mapping.getForeignKey();
			if (nonNull(foreignKey) && formerKey.equals(foreignKey.getName())) {
				foreignKey.setName(joinColumns.get(0).getName());
				foreignKey.setForeignKeyDefinition(joinColumns.get(0).getName());
			}
			if (renamed.isEmpty()) {
				context.info(MappingContext.DIAGNOSTIC_SOURCE, String.format(
						"Reference '%s.%s' shares the derived foreign key column '%s' with another reference "
								+ "of its class and is stored in '%s' instead. Declare join columns to choose another.",
						reference.getEContainingClass().getName(), reference.getName(), formerKey,
						String.join(", ", joinColumns.stream().map(JoinColumn::getName).toList())),
						reference);
			}
			renamed = names(joinColumns);
		}
		columns.put(reference, renamed);
	}

	private static String referencedColumn(JoinColumn joinColumn) {
		String referenced = joinColumn.getReferencedColumnName();
		return referenced.substring(referenced.indexOf('.') + 1);
	}

	private static List<JoinColumn> joinColumns(BaseRef mapping) {
		if (mapping instanceof OneToOne oneToOne) {
			return oneToOne.getJoinColumn();
		}
		if (mapping instanceof ManyToOne manyToOne) {
			return manyToOne.getJoinColumn();
		}
		return List.of();
	}

	private static List<String> names(List<JoinColumn> joinColumns) {
		return joinColumns.stream().map(jc -> jc.getName().toLowerCase(Locale.ROOT)).toList();
	}
}
