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
package org.eclipse.fennec.persistence.ecore;

import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.JDBCType;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.eclipse.fennec.persistence.ecore.DatabaseEcoreParser.ColumnInfo;
import org.eclipse.fennec.persistence.ecore.DatabaseEcoreParser.Namespace;

/**
 * The vendor seam of the schema import (issue #303): what a database tells about a column's
 * value set only through its own catalog. Generic JDBC metadata knows neither a PostgreSQL
 * {@code ENUM} type's values, nor MariaDB's {@code ENUM}'s values, nor a {@code CHECK IN}
 * constraint.
 * <p>
 * The dialect is chosen by {@link DatabaseMetaData#getDatabaseProductName()}. An unknown
 * product gets {@link #GENERIC}, which asks nothing and leaves the generic type mapping alone.
 * <p>
 * A {@code CHECK} constraint is recognised only in the shapes each vendor renders a plain
 * {@code column IN ('A', 'B')} as, measured on h2 2.5, PostgreSQL 17 and MariaDB 11.8. Any
 * other clause is left untouched: a wrong enumeration is worse than a string.
 */
abstract class SchemaDialect {

	/**
	 * The value set of a column. {@code typeName} names a database type that several columns
	 * share — a PostgreSQL {@code CREATE TYPE … AS ENUM} — and is {@code null} for a value set
	 * that belongs to the column alone.
	 */
	record EnumHint(String typeName, List<String> values, String origin) {}

	/**
	 * What a table's catalog says about its columns: the enumerations, the columns that look
	 * like a boolean emulation, and what could not be read.
	 */
	record ColumnHints(Map<String, EnumHint> enums, Map<String, List<String>> booleanLike, List<String> problems) {

		static ColumnHints none() {
			return new ColumnHints(Map.of(), Map.of(), List.of());
		}
	}

	/** A recognised {@code column IN (…)}: the column as the clause names it and its values. */
	record InList(String column, boolean quoted, List<String> strings, List<String> numbers) {}

	private static final Set<JDBCType> CHARACTER_TYPES = Set.of(JDBCType.CHAR, JDBCType.VARCHAR,
			JDBCType.LONGVARCHAR, JDBCType.NCHAR, JDBCType.NVARCHAR, JDBCType.LONGNVARCHAR, JDBCType.CLOB,
			JDBCType.NCLOB);

	private static final Set<Set<String>> BOOLEAN_PAIRS = Set.of(Set.of("Y", "N"), Set.of("J", "N"),
			Set.of("T", "F"), Set.of("TRUE", "FALSE"), Set.of("YES", "NO"), Set.of("1", "0"));

	private static final String CHECK_QUERY = "SELECT cc.CHECK_CLAUSE FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS tc"
			+ " JOIN INFORMATION_SCHEMA.CHECK_CONSTRAINTS cc ON cc.CONSTRAINT_SCHEMA = tc.CONSTRAINT_SCHEMA"
			+ " AND cc.CONSTRAINT_NAME = tc.CONSTRAINT_NAME"
			+ " WHERE tc.CONSTRAINT_TYPE = 'CHECK' AND tc.TABLE_SCHEMA = ? AND tc.TABLE_NAME = ?";

	static final SchemaDialect GENERIC = new SchemaDialect("generic") {

		@Override
		ColumnHints columnHints(Connection con, Namespace ns, String table, List<ColumnInfo> columns) {
			return ColumnHints.none();
		}

		@Override
		InList parseInList(String clause) {
			return null;
		}

		@Override
		boolean sameColumn(InList in, String column) {
			return false;
		}
	};

	private final String id;

	SchemaDialect(String id) {
		this.id = id;
	}

	/** The dialect for a database, {@link #GENERIC} for any product not measured. */
	static SchemaDialect of(DatabaseMetaData metaData) throws SQLException {
		String product = metaData.getDatabaseProductName();
		if (isNull(product)) {
			return GENERIC;
		}
		String name = product.toLowerCase(Locale.ROOT);
		if (name.equals("h2")) {
			return new H2();
		}
		if (name.equals("postgresql")) {
			return new PostgreSql();
		}
		if (name.equals("mariadb") || name.equals("mysql")) {
			return new MariaDb();
		}
		return GENERIC;
	}

	/** The dialect's id, as diagnostics name it: {@code h2}, {@code postgresql}, {@code mariadb}. */
	String id() {
		return id;
	}

	/**
	 * The value sets of a table's columns. Catalog queries that fail are reported in
	 * {@link ColumnHints#problems()}: the columns then keep their base type.
	 */
	ColumnHints columnHints(Connection con, Namespace ns, String table, List<ColumnInfo> columns) {
		Map<String, EnumHint> enums = new LinkedHashMap<>();
		Map<String, List<String>> booleanLike = new LinkedHashMap<>();
		List<String> problems = new ArrayList<>();
		try {
			enums.putAll(vendorEnums(con, ns, table, columns));
		} catch (SQLException e) {
			problems.add("enumeration types of table '" + table + "' could not be read (" + e.getMessage() + ")");
		}
		List<String> clauses;
		try {
			clauses = checkClauses(con, ns, table);
		} catch (SQLException e) {
			problems.add("CHECK constraints of table '" + table + "' could not be read (" + e.getMessage() + ")");
			clauses = List.of();
		}
		Map<String, InList> lists = new LinkedHashMap<>();
		Set<String> ambiguous = new HashSet<>();
		for (String clause : clauses) {
			InList in = parseInList(clause);
			if (isNull(in)) {
				continue;
			}
			ColumnInfo column = columns.stream().filter(c -> sameColumn(in, c.name())).findFirst().orElse(null);
			if (isNull(column)) {
				continue;
			}
			// two value lists for one column: which one holds is not certain — use neither
			if (nonNull(lists.putIfAbsent(column.name(), in))) {
				ambiguous.add(column.name());
			}
		}
		for (ColumnInfo column : columns) {
			InList in = lists.get(column.name());
			if (isNull(in) || ambiguous.contains(column.name())) {
				continue;
			}
			if (!in.strings().isEmpty() && isCharacter(column)) {
				if (isBooleanPair(in.strings())) {
					booleanLike.put(column.name(), in.strings());
				}
				enums.putIfAbsent(column.name(), new EnumHint(null, in.strings(), "CHECK constraint"));
			} else if (!in.numbers().isEmpty() && isBooleanPair(in.numbers())) {
				booleanLike.put(column.name(), in.numbers());
			}
		}
		return new ColumnHints(enums, booleanLike, problems);
	}

	/** The enumerations the vendor's own type system declares, by column name. */
	Map<String, EnumHint> vendorEnums(Connection con, Namespace ns, String table, List<ColumnInfo> columns)
			throws SQLException {
		return Map.of();
	}

	/** The text of every {@code CHECK} constraint of a table, as the vendor renders it. */
	List<String> checkClauses(Connection con, Namespace ns, String table) throws SQLException {
		List<String> clauses = new ArrayList<>();
		try (PreparedStatement statement = con.prepareStatement(CHECK_QUERY)) {
			statement.setString(1, ns.name());
			statement.setString(2, table);
			try (ResultSet rs = statement.executeQuery()) {
				while (rs.next()) {
					String clause = rs.getString(1);
					if (nonNull(clause)) {
						clauses.add(clause.strip());
					}
				}
			}
		}
		return clauses;
	}

	/** A {@code CHECK} clause in this vendor's rendering of {@code column IN (…)}, or {@code null}. */
	abstract InList parseInList(String clause);

	/** Whether the column a clause names is the given column of the table. */
	abstract boolean sameColumn(InList in, String column);

	private static boolean isCharacter(ColumnInfo column) {
		try {
			return CHARACTER_TYPES.contains(JDBCType.valueOf(column.dataType()));
		} catch (IllegalArgumentException e) {
			return false;
		}
	}

	private static boolean isBooleanPair(List<String> values) {
		if (values.size() != 2) {
			return false;
		}
		Set<String> upper = new HashSet<>();
		values.forEach(v -> upper.add(v.strip().toUpperCase(Locale.ROOT)));
		return BOOLEAN_PAIRS.contains(upper);
	}

	// ----------------------------------------------------------------- shared parsing

	/** Removes parentheses that enclose the whole text, as often as they do. */
	static String stripOuterParentheses(String text) {
		String result = text.strip();
		while (result.startsWith("(") && closingParenthesis(result, 0) == result.length() - 1) {
			result = result.substring(1, result.length() - 1).strip();
		}
		return result;
	}

	/** The index of the parenthesis closing the one at {@code open}, quotes respected; -1 if none. */
	static int closingParenthesis(String text, int open) {
		int depth = 0;
		char quote = 0;
		for (int i = open; i < text.length(); i++) {
			char c = text.charAt(i);
			if (quote != 0) {
				if (c == '\\' && quote == '\'' && i + 1 < text.length()) {
					i++;
				} else if (c == quote) {
					quote = 0;
				}
			} else if (c == '\'' || c == '"' || c == '`') {
				quote = c;
			} else if (c == '(') {
				depth++;
			} else if (c == ')' && --depth == 0) {
				return i;
			}
		}
		return -1;
	}

	/**
	 * Splits a value list at the commas outside quotes. Every item must be a string literal
	 * (with an optional {@code ::type} cast) or every item a number; anything else is not a
	 * value list and gives {@code null}.
	 */
	static InList values(String column, boolean quoted, String list, boolean backslashEscapes) {
		List<String> items = new ArrayList<>();
		StringBuilder current = new StringBuilder();
		boolean inQuote = false;
		for (int i = 0; i < list.length(); i++) {
			char c = list.charAt(i);
			if (inQuote && backslashEscapes && c == '\\' && i + 1 < list.length()) {
				current.append(c).append(list.charAt(++i));
				continue;
			}
			if (c == '\'') {
				inQuote = !inQuote;
			}
			if (c == ',' && !inQuote) {
				items.add(current.toString().strip());
				current.setLength(0);
			} else {
				current.append(c);
			}
		}
		items.add(current.toString().strip());
		List<String> strings = new ArrayList<>();
		List<String> numbers = new ArrayList<>();
		Pattern stringItem = backslashEscapes ? MARIADB_STRING : STANDARD_STRING;
		for (String item : items) {
			Matcher string = stringItem.matcher(item);
			Matcher number = NUMBER_ITEM.matcher(item);
			if (string.matches()) {
				strings.add(unescape(string.group(1), backslashEscapes));
			} else if (number.matches()) {
				numbers.add(number.group(1));
			} else {
				return null;
			}
		}
		if (!strings.isEmpty() && !numbers.isEmpty()) {
			return null;
		}
		return new InList(column, quoted, strings, numbers);
	}

	private static final Pattern STANDARD_STRING = Pattern.compile("'((?:[^']|'')*)'(?:::[a-z ]+)?");
	private static final Pattern MARIADB_STRING = Pattern.compile("'((?:[^'\\\\]|''|\\\\.)*)'");
	private static final Pattern NUMBER_ITEM = Pattern.compile("([+-]?\\d+(?:\\.\\d+)?)(?:::[a-z ]+)?");

	private static String unescape(String literal, boolean backslashEscapes) {
		if (!backslashEscapes) {
			return literal.replace("''", "'");
		}
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < literal.length(); i++) {
			char c = literal.charAt(i);
			if (c == '\\' && i + 1 < literal.length()) {
				sb.append(literal.charAt(++i));
			} else if (c == '\'' && i + 1 < literal.length() && literal.charAt(i + 1) == '\'') {
				sb.append('\'');
				i++;
			} else {
				sb.append(c);
			}
		}
		return sb.toString();
	}

	// ----------------------------------------------------------------- vendors

	/** H2 renders {@code "ST" IN('A', 'B')}; its inline {@code ENUM(…)} type the generic path reads. */
	static final class H2 extends SchemaDialect {

		private static final Pattern IN = Pattern.compile("(?s)^\"((?:[^\"]|\"\")+)\"\\s+IN\\s*\\((.*)\\)$");

		H2() {
			super("h2");
		}

		@Override
		InList parseInList(String clause) {
			Matcher matcher = IN.matcher(stripOuterParentheses(clause));
			return matcher.matches() ? values(matcher.group(1).replace("\"\"", "\""), true, matcher.group(2), false)
					: null;
		}

		@Override
		boolean sameColumn(InList in, String column) {
			return in.column().equals(column);
		}
	}

	/**
	 * PostgreSQL keeps an enumeration as a type of its own ({@code TYPE_NAME} is the type's
	 * name, the values are in {@code pg_enum}), and renders {@code st IN ('A', 'B')} as
	 * {@code ((st)::text = ANY ((ARRAY['A'::character varying, …])::text[]))}, or without the
	 * casts on {@code text} and {@code bpchar} columns.
	 */
	static final class PostgreSql extends SchemaDialect {

		private static final Pattern ANY = Pattern.compile(
				"(?s)^\\(?(?:\"((?:[^\"]|\"\")+)\"|([a-z_][a-z0-9_$]*))\\)?(?:::[a-z ]+)?\\s*=\\s*ANY\\s*\\((.*)\\)$");
		private static final Pattern ARRAY = Pattern.compile("(?s)^ARRAY\\[(.*)\\](?:\\)?::[a-z ]+\\[\\])?$");
		private static final Pattern CAST_ARRAY = Pattern.compile("(?s)^\\((ARRAY\\[.*\\])\\)::[a-z ]+\\[\\]$");
		private static final Pattern QUALIFIED_TYPE = Pattern.compile(
				"^\"?((?:[^\"]|\"\")+?)\"?\\.\"?((?:[^\"]|\"\")+)\"?$");
		private static final String ENUM_QUERY = "SELECT n.nspname, t.typname, e.enumlabel FROM pg_type t"
				+ " JOIN pg_enum e ON e.enumtypid = t.oid JOIN pg_namespace n ON n.oid = t.typnamespace"
				+ " ORDER BY n.nspname, t.typname, e.enumsortorder";

		/** schema → type → values, read once per parse. */
		private Map<String, Map<String, List<String>>> enumTypes;

		PostgreSql() {
			super("postgresql");
		}

		@Override
		Map<String, EnumHint> vendorEnums(Connection con, Namespace ns, String table, List<ColumnInfo> columns)
				throws SQLException {
			Map<String, EnumHint> hints = new LinkedHashMap<>();
			for (ColumnInfo column : columns) {
				if (column.dataType() == Types.VARCHAR || column.dataType() == Types.OTHER) {
					EnumHint hint = enumType(con, ns, column.typeName());
					if (nonNull(hint)) {
						hints.put(column.name(), hint);
					}
				}
			}
			return hints;
		}

		private EnumHint enumType(Connection con, Namespace ns, String typeName) throws SQLException {
			if (isNull(typeName)) {
				return null;
			}
			if (isNull(enumTypes)) {
				enumTypes = new HashMap<>();
				try (PreparedStatement statement = con.prepareStatement(ENUM_QUERY);
						ResultSet rs = statement.executeQuery()) {
					while (rs.next()) {
						enumTypes.computeIfAbsent(rs.getString(1), k -> new LinkedHashMap<>())
								.computeIfAbsent(rs.getString(2), k -> new ArrayList<>()).add(rs.getString(3));
					}
				}
			}
			// the driver reports a visible type by its name, another schema's as "schema"."type"
			String schema = ns.schema();
			String name = typeName;
			Matcher qualified = QUALIFIED_TYPE.matcher(typeName);
			if (typeName.contains(".") && qualified.matches()) {
				schema = qualified.group(1).replace("\"\"", "\"");
				name = qualified.group(2).replace("\"\"", "\"");
			} else if (name.startsWith("\"") && name.endsWith("\"") && name.length() > 1) {
				name = name.substring(1, name.length() - 1).replace("\"\"", "\"");
			}
			List<String> values = enumTypes.getOrDefault(schema, Map.of()).get(name);
			if (isNull(values)) {
				// a visible type from another schema on the search path, if it is unique
				List<List<String>> found = new ArrayList<>();
				for (Map<String, List<String>> types : enumTypes.values()) {
					if (types.containsKey(name)) {
						found.add(types.get(name));
					}
				}
				values = found.size() == 1 ? found.get(0) : null;
			}
			return isNull(values) ? null : new EnumHint(name, List.copyOf(values), "enumeration type '" + name + "'");
		}

		@Override
		InList parseInList(String clause) {
			Matcher any = ANY.matcher(stripOuterParentheses(clause));
			if (!any.matches()) {
				return null;
			}
			Matcher array = ARRAY.matcher(stripOuterParentheses(any.group(3)));
			if (!array.matches()) {
				// "(ARRAY[…])::text[]": the parentheses close before the cast
				String inner = any.group(3).strip();
				Matcher cast = CAST_ARRAY.matcher(inner);
				if (!cast.matches()) {
					return null;
				}
				array = ARRAY.matcher(cast.group(1));
				if (!array.matches()) {
					return null;
				}
			}
			boolean quoted = nonNull(any.group(1));
			String column = quoted ? any.group(1).replace("\"\"", "\"") : any.group(2);
			return values(column, quoted, array.group(1), false);
		}

		@Override
		boolean sameColumn(InList in, String column) {
			return in.column().equals(column);
		}
	}

	/**
	 * MariaDB and MySQL: Connector/J reports {@code TYPE_NAME = ENUM} without the values, which
	 * {@code information_schema.COLUMNS.COLUMN_TYPE} spells as {@code enum('a','b')}. A check
	 * renders as {@code `ST` in ('A','B')}, with backslash escapes in the literals.
	 */
	static final class MariaDb extends SchemaDialect {

		private static final Pattern IN = Pattern.compile("(?si)^`((?:[^`]|``)+)`\\s+in\\s*\\((.*)\\)$");
		private static final String COLUMN_TYPE_QUERY = "SELECT COLUMN_NAME, COLUMN_TYPE FROM information_schema.COLUMNS"
				+ " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?";

		MariaDb() {
			super("mariadb");
		}

		@Override
		Map<String, EnumHint> vendorEnums(Connection con, Namespace ns, String table, List<ColumnInfo> columns)
				throws SQLException {
			if (columns.stream().noneMatch(c -> "ENUM".equalsIgnoreCase(c.typeName()))) {
				return Map.of();
			}
			Map<String, EnumHint> hints = new LinkedHashMap<>();
			try (PreparedStatement statement = con.prepareStatement(COLUMN_TYPE_QUERY)) {
				statement.setString(1, ns.name());
				statement.setString(2, table);
				try (ResultSet rs = statement.executeQuery()) {
					while (rs.next()) {
						List<String> values = DatabaseEcoreParser.inlineEnumValues(rs.getString(2));
						if (nonNull(values)) {
							hints.put(rs.getString(1), new EnumHint(null, values, "ENUM column type"));
						}
					}
				}
			}
			return hints;
		}

		@Override
		InList parseInList(String clause) {
			Matcher matcher = IN.matcher(stripOuterParentheses(clause));
			return matcher.matches() ? values(matcher.group(1).replace("``", "`"), true, matcher.group(2), true) : null;
		}

		@Override
		boolean sameColumn(InList in, String column) {
			// column names are case-insensitive in MariaDB and MySQL
			return in.column().equalsIgnoreCase(column);
		}
	}
}
