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

import static org.assertj.core.api.Assertions.assertThat;

import org.eclipse.fennec.persistence.ecore.SchemaDialect.InList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * The {@code CHECK} shapes each vendor renders {@code column IN (…)} as (issue #303). The
 * strings are the ones h2 2.5, PostgreSQL 17 and MariaDB 11.8 return from
 * {@code INFORMATION_SCHEMA.CHECK_CONSTRAINTS}; every other shape must stay unrecognised.
 */
class SchemaDialectTest {

	@Nested
	@DisplayName("h2")
	class H2 {

		private final SchemaDialect dialect = new SchemaDialect.H2();

		@Test
		void aStringListIsRecognised() {
			InList in = dialect.parseInList("\"ST\" IN('A', 'B', 'it''s')");
			assertThat(in.column()).isEqualTo("ST");
			assertThat(in.strings()).containsExactly("A", "B", "it's");
			assertThat(in.numbers()).isEmpty();
			assertThat(dialect.sameColumn(in, "ST")).isTrue();
			assertThat(dialect.sameColumn(in, "st")).as("H2 quotes the exact name").isFalse();
		}

		@Test
		void aNumberListIsRecognisedAsNumbers() {
			InList in = dialect.parseInList("\"FL\" IN(0, 1)");
			assertThat(in.strings()).isEmpty();
			assertThat(in.numbers()).containsExactly("0", "1");
		}

		@Test
		void otherShapesAreNotRecognised() {
			assertThat(dialect.parseInList("(\"BOTH2\" IN('p', 'q'))\n    AND (\"RNG\" < 10)")).isNull();
			assertThat(dialect.parseInList("\"RNG\" > 0")).isNull();
			assertThat(dialect.parseInList("\"ST\" IN('A', UPPER('b'))")).isNull();
		}
	}

	@Nested
	@DisplayName("postgresql")
	class PostgreSql {

		private final SchemaDialect dialect = new SchemaDialect.PostgreSql();

		@Test
		void aVarcharListWithCastsIsRecognised() {
			InList in = dialect.parseInList("((st)::text = ANY ((ARRAY['A'::character varying, "
					+ "'B'::character varying, 'it''s'::character varying])::text[]))");
			assertThat(in.column()).isEqualTo("st");
			assertThat(in.strings()).containsExactly("A", "B", "it's");
			assertThat(dialect.sameColumn(in, "st")).isTrue();
		}

		@Test
		void textAndBpcharListsAreRecognised() {
			assertThat(dialect.parseInList("(tx = ANY (ARRAY['x'::text, 'y'::text]))").strings())
					.containsExactly("x", "y");
			assertThat(dialect.parseInList("(yn = ANY (ARRAY['Y'::bpchar, 'N'::bpchar]))").strings())
					.containsExactly("Y", "N");
		}

		@Test
		void aQuotedColumnKeepsItsCase() {
			InList in = dialect.parseInList("((\"Status\")::text = ANY ((ARRAY['a'::character varying])::text[]))");
			assertThat(in.column()).isEqualTo("Status");
			assertThat(dialect.sameColumn(in, "Status")).isTrue();
			assertThat(dialect.sameColumn(in, "status")).isFalse();
		}

		@Test
		void aNumberListIsRecognisedAsNumbers() {
			assertThat(dialect.parseInList("(fl = ANY (ARRAY[0, 1]))").numbers()).containsExactly("0", "1");
		}

		@Test
		void otherShapesAreNotRecognised() {
			assertThat(dialect.parseInList("(((both2)::text = ANY ((ARRAY['p'::character varying, "
					+ "'q'::character varying])::text[])) AND (rng < 10))")).isNull();
			assertThat(dialect.parseInList("(rng > 0)")).isNull();
			assertThat(dialect.parseInList("id IS NOT NULL")).isNull();
			assertThat(dialect.parseInList("(st = ANY (other_column))")).isNull();
		}
	}

	@Nested
	@DisplayName("mariadb")
	class MariaDb {

		private final SchemaDialect dialect = new SchemaDialect.MariaDb();

		@Test
		void aStringListWithBackslashEscapesIsRecognised() {
			InList in = dialect.parseInList("`ST` in ('A','B','it\\'s')");
			assertThat(in.column()).isEqualTo("ST");
			assertThat(in.strings()).containsExactly("A", "B", "it's");
			assertThat(dialect.sameColumn(in, "st")).as("case-insensitive column names").isTrue();
		}

		@Test
		void aNumberListIsRecognisedAsNumbers() {
			assertThat(dialect.parseInList("`FL` in (0,1)").numbers()).containsExactly("0", "1");
		}

		@Test
		void otherShapesAreNotRecognised() {
			assertThat(dialect.parseInList("`BOTH2` in ('p','q') and `RNG` < 10")).isNull();
			assertThat(dialect.parseInList("`RNG` > 0")).isNull();
		}
	}

	@Test
	void anUnknownProductRecognisesNothing() {
		assertThat(SchemaDialect.GENERIC.parseInList("\"ST\" IN('A', 'B')")).isNull();
	}

	@Test
	void outerParenthesesAreStrippedOnlyWhenTheyEncloseEverything() {
		assertThat(SchemaDialect.stripOuterParentheses("((a = 1))")).isEqualTo("a = 1");
		assertThat(SchemaDialect.stripOuterParentheses("(a = 1) AND (b = 2)")).isEqualTo("(a = 1) AND (b = 2)");
		assertThat(SchemaDialect.stripOuterParentheses("('(' = x)")).isEqualTo("'(' = x");
	}
}
