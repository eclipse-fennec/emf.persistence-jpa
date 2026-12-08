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
import org.eclipse.fennec.persistence.eorm.EORMFactory;
import org.eclipse.fennec.persistence.eorm.EFeatureObject;
import org.eclipse.fennec.persistence.eorm.Entity;
import org.eclipse.fennec.persistence.eorm.EntityMappings;
import org.eclipse.fennec.persistence.eorm.ForeignKey;
import org.eclipse.fennec.persistence.eorm.JoinColumn;
import org.eclipse.fennec.persistence.eorm.ManyToOne;
import org.eclipse.fennec.persistence.eorm.OneToMany;
import org.eclipse.fennec.persistence.eorm.OneToOne;
import org.eclipse.fennec.persistence.eorm.UniqueConstraint;
import org.eclipse.fennec.persistence.helper.DatabaseAnnotations;
import org.eclipse.fennec.persistence.helper.EMaps;
import org.eclipse.fennec.persistence.helper.ReservedWords;
import org.eclipse.fennec.persistence.helper.ReservedWords.Kind;
import org.eclipse.fennec.persistence.orm.MappingContext;
import org.eclipse.fennec.persistence.orm.helper.MappingHelper;

/**
 * Gives every reference a foreign key column of its own (issue #438): the single-valued ones
 * in the table of their class, and the many-valued containments in the table of the contained
 * class — see {@link #separateContainments(EntityMappings)} for those.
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

	/**
	 * @param entityMappings the finished mappings
	 * @param singleValued whether the single-valued references are separated too — a strict
	 *        mapping names them after their feature already
	 */
	void separate(EntityMappings entityMappings, boolean singleValued) {
		separateContainments(entityMappings);
		if (singleValued) {
			separate(entityMappings);
		}
	}

	private void separate(EntityMappings entityMappings) {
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

	// ── many-valued containment ──────────────────────────────────────────

	/**
	 * A many-valued containment keeps its foreign key in the table of the contained class, named
	 * after the owner: {@code <owner>_id}. Two containments of one class in the same table —
	 * {@code Walk.xs} and {@code Walk.ys}, both of {@code Ref} — shared that column, and a row no
	 * longer said which of the two lists it belongs to: the unit started and the lists came back
	 * wrong. Each gets {@code <owner>_<feature>_id}; this holds for a strict mapping as well,
	 * which names the column no differently.
	 */
	private void separateContainments(EntityMappings entityMappings) {
		Map<EReference, List<OneToMany>> containments = new LinkedHashMap<>();
		for (Entity entity : entityMappings.getEntity()) {
			if (isNull(entity.getAttributes())) {
				continue;
			}
			for (OneToMany oneToMany : entity.getAttributes().getOneToMany()) {
				if (isNull(oneToMany.getMappedBy()) && oneToMany.getJoinColumn().size() == 1
						&& oneToMany.getAccessibleObject() instanceof EFeatureObject featureObject
						&& featureObject.getFeature() instanceof EReference reference
						&& reference.isContainment()) {
					containments.computeIfAbsent(reference, r -> new ArrayList<>()).add(oneToMany);
				}
			}
		}
		// one group per table and column: the same owner, and targets that share a table
		Map<List<Object>, List<EReference>> groups = new LinkedHashMap<>();
		containments.forEach((reference, oneToManys) -> groups.computeIfAbsent(
				List.of(tableOf(reference.getEReferenceType()),
						oneToManys.get(0).getJoinColumn().get(0).getName().toLowerCase(Locale.ROOT)),
				k -> new ArrayList<>()).add(reference));
		for (List<EReference> group : groups.values()) {
			if (group.size() > 1) {
				renameContainments(group, containments);
			}
		}
	}

	private void renameContainments(List<EReference> group, Map<EReference, List<OneToMany>> containments) {
		String formerKey = containments.get(group.get(0)).get(0).getJoinColumn().get(0).getName();
		List<String[]> mapKeys = new ArrayList<>();
		for (EReference reference : group) {
			String name = reference.getEContainingClass().getName().toLowerCase(Locale.ROOT) + "_"
					+ MappingHelper.getColumnName(reference, context.isUseNamesFromExtendedMetaData())
							.toLowerCase(Locale.ROOT)
					+ "_id";
			for (OneToMany oneToMany : containments.get(reference)) {
				JoinColumn joinColumn = oneToMany.getJoinColumn().get(0);
				joinColumn.setName(name);
				// a row of the other list has no owner in this column
				joinColumn.setNullable(true);
				ForeignKey foreignKey = oneToMany.getForeignKey();
				if (nonNull(foreignKey) && formerKey.equals(foreignKey.getName())) {
					foreignKey.setName(name);
					foreignKey.setForeignKeyDefinition(name);
				}
			}
			if (EMaps.isMap(reference)) {
				mapKeys.add(new String[] { name });
			}
			context.info(MappingContext.DIAGNOSTIC_SOURCE, String.format(
					"Containment '%s.%s' shares the derived foreign key column '%s' with another containment "
							+ "of its class and is stored in '%s' instead.",
					reference.getEContainingClass().getName(), reference.getName(), formerKey, name), reference);
		}
		separateMapKeyConstraints(group, formerKey, mapKeys);
	}

	/**
	 * A map's entry table says "one key, one entry" with a unique constraint over the owner
	 * column and the key (issue #185). Both maps declared it over the shared column; each gets
	 * it over its own.
	 */
	private void separateMapKeyConstraints(List<EReference> group, String formerKey, List<String[]> mapKeys) {
		for (EReference reference : group) {
			Entity entry = context.getEntity(reference.getEReferenceType());
			if (isNull(entry) || isNull(entry.getTable())) {
				continue;
			}
			List<UniqueConstraint> shared = entry.getTable().getUniqueConstraint().stream()
					.filter(constraint -> constraint.getColumnName().contains(formerKey))
					.toList();
			if (shared.isEmpty()) {
				continue;
			}
			entry.getTable().getUniqueConstraint().removeAll(shared);
			for (String[] mapKey : mapKeys) {
				UniqueConstraint constraint = EORMFactory.eINSTANCE.createUniqueConstraint();
				shared.get(0).getColumnName().forEach(column -> constraint.getColumnName()
						.add(formerKey.equals(column) ? mapKey[0] : column));
				entry.getTable().getUniqueConstraint().add(constraint);
			}
		}
	}

	/** The table the rows of the given class are in — a SINGLE_TABLE or JOINED child names its root's */
	private String tableOf(EClass eClass) {
		Entity entity = context.getEntity(eClass);
		return isNull(entity) || isNull(entity.getTable()) || isNull(entity.getTable().getName())
				? eClass.getName() : entity.getTable().getName();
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
