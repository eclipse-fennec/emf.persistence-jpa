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
package org.eclipse.fennec.persistence.eclipselink.dynamic;

import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;

import java.util.Collection;

import org.eclipse.persistence.descriptors.ClassDescriptor;
import org.eclipse.persistence.dynamic.DynamicType;
import org.eclipse.persistence.internal.helper.DatabaseField;
import org.eclipse.persistence.internal.helper.DatabaseTable;
import org.eclipse.persistence.mappings.DatabaseMapping;
import org.eclipse.persistence.mappings.OneToManyMapping;
import org.eclipse.persistence.sessions.DatabaseSession;
import org.eclipse.persistence.tools.schemaframework.DefaultTableGenerator;
import org.eclipse.persistence.tools.schemaframework.DynamicSchemaManager;
import org.eclipse.persistence.tools.schemaframework.FieldDefinition;
import org.eclipse.persistence.tools.schemaframework.TableCreator;
import org.eclipse.persistence.tools.schemaframework.TableDefinition;

/**
 * A {@link DynamicSchemaManager} whose extend step finds existing columns the way EclipseLink's
 * JPA metadata processing would (issue #320).
 * <p>
 * {@code TableCreator.extendTables} hashes the existing columns with upper-case comparison when
 * the platform forces field names to upper case — which the JPA deploy enables by default
 * ({@code eclipselink.jpa.uppercase-column-names}) — and looks each wanted field up by
 * {@link DatabaseField} equality. The metadata path marks every non-delimited field with
 * {@code useUpperCaseForComparisons(true)} in that case; dynamic types are built without it, so on
 * H2, which folds identifiers to upper case, {@code id} never matched {@code ID} and every column
 * was added again, each {@code ALTER} failing and being swallowed.
 * <p>
 * The field definitions of the default table creator get <em>copies</em> of their fields with the
 * comparison mode set: the originals are hashed into the initialized descriptors, and flipping
 * their mode would break those lookups. The copies only serve the extend lookup; the DDL is
 * written from the field definition's name either way. Delimited identifiers stay case-sensitive.
 *
 * @author Mark Hoffmann
 * @since 24.09.2026
 */
class EDynamicSchemaManager extends DynamicSchemaManager {

	EDynamicSchemaManager(DatabaseSession session) {
		super(session);
	}

	@Override
	protected TableCreator getDefaultTableCreator(boolean generateFKConstraints) {
		TableCreator creator = super.getDefaultTableCreator(generateFKConstraints);
		addTargetColumnsOfTablePerClassOwners(creator);
		if (getSession().getPlatform().shouldForceFieldNamesToUpperCase()) {
			creator.getTableDefinitions().forEach(EDynamicSchemaManager::compareCaseInsensitively);
		}
		return creator;
	}

	/**
	 * The create step builds its table creator itself and never asks
	 * {@link #getDefaultTableCreator(boolean)}; it is the same creator, with the same gap.
	 */
	@Override
	public void createTables(boolean generateFKConstraints, DynamicType... entityTypes) {
		createFilteredTables(generateFKConstraints);
	}

	@Override
	public void createTables(boolean generateFKConstraints, Collection<DynamicType> entityTypes) {
		createFilteredTables(generateFKConstraints);
	}

	private void createFilteredTables(boolean generateFKConstraints) {
		TableCreator creator = new DefaultTableGenerator(getSession().getProject(), generateFKConstraints)
				.generateFilteredDefaultTableCreator(getSession());
		addTargetColumnsOfTablePerClassOwners(creator);
		creator.setIgnoreDatabaseException(true);
		creator.createTables((DatabaseSession) getSession(), this);
	}

	/**
	 * Gives the columns a one-to-many keeps in its target table their place there, where the
	 * owner belongs to a TABLE_PER_CLASS hierarchy: the foreign key and the order column.
	 * <p>
	 * {@code DefaultTableGenerator.addForeignKeyFieldToSourceTargetTable(OneToManyMapping)} leaves
	 * such an owner at once — the foreign key constraint it is about to add cannot name one
	 * table for a key every concrete class keeps in its own — and the columns, which it adds on
	 * the same way, go with it. The mapping then wrote columns the schema never got
	 * ({@code Column "..._ORDER" not found}, found with issue #437). The constraint stays out.
	 */
	@SuppressWarnings("removal")
	private void addTargetColumnsOfTablePerClassOwners(TableCreator creator) {
		for (ClassDescriptor descriptor : getSession().getProject().getOrderedDescriptors()) {
			if (!descriptor.hasTablePerClassPolicy()) {
				continue;
			}
			for (DatabaseMapping mapping : descriptor.getMappings()) {
				if (!(mapping instanceof OneToManyMapping oneToMany) || isNull(oneToMany.getReferenceDescriptor())) {
					continue;
				}
				DatabaseTable targetTable = oneToMany.getReferenceDescriptor().getDefaultTable();
				oneToMany.getTargetForeignKeysToSourceKeys().forEach((foreignKey, sourceKey) -> {
					FieldDefinition keyDefinition = fieldDefinition(creator, tableOf(sourceKey, descriptor.getDefaultTable()), sourceKey);
					if (isNull(keyDefinition)) {
						return;
					}
					FieldDefinition fieldDefinition = (FieldDefinition) keyDefinition.clone();
					fieldDefinition.setName(foreignKey.getNameDelimited(getSession().getPlatform()));
					fieldDefinition.setDatabaseField(foreignKey);
					fieldDefinition.setIsPrimaryKey(false);
					fieldDefinition.setIsIdentity(false);
					fieldDefinition.setUnique(false);
					fieldDefinition.setShouldAllowNull(true);
					addField(creator, tableOf(foreignKey, targetTable), fieldDefinition);
				});
				DatabaseField orderField = oneToMany.getListOrderField();
				if (nonNull(orderField)) {
					FieldDefinition fieldDefinition = new FieldDefinition(
							orderField.getNameDelimited(getSession().getPlatform()), Integer.class);
					fieldDefinition.setDatabaseField(orderField);
					addField(creator, tableOf(orderField, targetTable), fieldDefinition);
				}
			}
		}
	}

	private static DatabaseTable tableOf(DatabaseField field, DatabaseTable fallback) {
		return field.hasTableName() ? field.getTable() : fallback;
	}

	private static TableDefinition tableDefinition(TableCreator creator, DatabaseTable table) {
		return creator.getTableDefinitions().stream()
				.filter(definition -> definition.getFullName().equals(table.getQualifiedName())
						|| definition.getName().equals(table.getName()))
				.findFirst()
				.orElse(null);
	}

	private FieldDefinition fieldDefinition(TableCreator creator, DatabaseTable table, DatabaseField field) {
		TableDefinition definition = tableDefinition(creator, table);
		if (isNull(definition)) {
			return null;
		}
		String column = field.getNameDelimited(getSession().getPlatform());
		return definition.getFields().stream()
				.filter(candidate -> column.equalsIgnoreCase(candidate.getName()))
				.findFirst()
				.orElse(null);
	}

	private static void addField(TableCreator creator, DatabaseTable table, FieldDefinition fieldDefinition) {
		TableDefinition definition = tableDefinition(creator, table);
		if (isNull(definition) || definition.getFields().stream()
				.anyMatch(existing -> existing.getName().equalsIgnoreCase(fieldDefinition.getName()))) {
			return;
		}
		definition.addField(fieldDefinition);
	}

	// FieldDefinition's field accessors are deprecated for removal in 4.0.9 without a
	// replacement, while TableCreator.extendTables still reads exactly that field for its
	// lookup; ExtendExistingTablesTest notices when a later version changes that
	@SuppressWarnings("removal")
	private static void compareCaseInsensitively(TableDefinition table) {
		for (FieldDefinition fieldDefinition : table.getFields()) {
			DatabaseField field = fieldDefinition.getDatabaseField();
			if (isNull(field) || field.shouldUseDelimiters()) {
				continue;
			}
			DatabaseField copy = field.clone();
			copy.useUpperCaseForComparisons(true);
			fieldDefinition.setDatabaseField(copy);
		}
	}
}
