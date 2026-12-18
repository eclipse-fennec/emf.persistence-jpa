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
package org.eclipse.fennec.persistence.tck;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.eclipse.emf.common.util.Diagnostic;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EClassifier;
import org.eclipse.emf.ecore.EEnum;
import org.eclipse.emf.ecore.EEnumLiteral;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EcorePackage;
import org.eclipse.emf.ecore.util.Diagnostician;
import org.eclipse.fennec.persistence.ecore.DatabaseEcoreParser;
import org.eclipse.fennec.persistence.ecore.ParseResult;
import org.eclipse.fennec.persistence.ecore.ParserSettings;
import org.eclipse.persistence.config.PersistenceUnitProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Value sets only the vendor catalog knows (issue #303), on every JPA flavor: a PostgreSQL
 * {@code ENUM} type, a MariaDB {@code ENUM} column, and a {@code CHECK (column IN (…))} as each
 * vendor renders it. One unrecognised shape stays a string, and a boolean emulation keeps its
 * type with an INFO, because the mapping cannot convert {@code 'Y'}/{@code 'N'} to a boolean.
 * <p>
 * Run per flavor: {@code -Djpa.test.flavor=postgres|mariadb -Djpa.container.cli=docker}.
 */
class JpaSchemaImportVendorTypesTest {

	private String url;
	private String user;
	private String password;

	@BeforeEach
	void setUp() throws SQLException {
		Map<String, Object> props = JpaTestSupport.jdbcProperties("vendortypes");
		url = (String) props.get(PersistenceUnitProperties.JDBC_URL);
		user = (String) props.get(PersistenceUnitProperties.JDBC_USER);
		password = (String) props.get(PersistenceUnitProperties.JDBC_PASSWORD);
		if (JpaTestSupport.isMariaDb()) {
			url = url.replace("?nullDatabaseMeansCurrent=true", "");
		} else if (!JpaTestSupport.isPostgres()) {
			url = url + ";DB_CLOSE_DELAY=-1";
		}
		boolean postgres = JpaTestSupport.isPostgres();
		try (Connection con = connection(); Statement stmt = con.createStatement()) {
			if (postgres) {
				stmt.execute("CREATE TYPE mood AS ENUM ('sad', 'ok', 'happy')");
				stmt.execute("CREATE TYPE \"Weird Mood\" AS ENUM ('a''b', 'c')");
			}
			String mood = postgres ? "mood" : "ENUM('sad', 'ok', 'happy')";
			stmt.execute("CREATE TABLE PROBE (ID BIGINT PRIMARY KEY, M " + mood + ", M2 " + mood
					+ (postgres ? ", W \"Weird Mood\"" : "")
					+ ", ST VARCHAR(10) CHECK (ST IN ('A', 'B', 'it''s'))"
					+ ", YN CHAR(1) CHECK (YN IN ('Y', 'N'))"
					+ ", FL SMALLINT CHECK (FL IN (0, 1))"
					+ ", RNG INT CHECK (RNG > 0)"
					+ ", BOTH2 VARCHAR(5), CONSTRAINT C_BOTH CHECK (BOTH2 IN ('p', 'q') AND RNG < 10))");
		}
	}

	@AfterEach
	void tearDown() throws SQLException {
		try (Connection con = connection(); Statement stmt = con.createStatement()) {
			stmt.execute("DROP TABLE PROBE");
			if (JpaTestSupport.isPostgres()) {
				stmt.execute("DROP TYPE mood");
				stmt.execute("DROP TYPE \"Weird Mood\"");
			}
		}
	}

	@Test
	void aCheckInListBecomesAnEnumeration() throws SQLException {
		ParseResult result = parse();
		EClass probe = probe(result);

		EEnum st = enumOf(probe, "st");
		assertThat(st.getELiterals()).extracting(EEnumLiteral::getLiteral).containsExactly("A", "B", "it's");
		assertThat(result.diagnostics()).anySatisfy(d -> {
			assertThat(d.getSeverity()).isEqualTo(Diagnostic.INFO);
			assertThat(d.getMessage()).containsIgnoringCase(".st'").contains("CHECK constraint");
		});
	}

	@Test
	void aVendorEnumerationBecomesAnEnumeration() throws SQLException {
		ParseResult result = parse();
		EClass probe = probe(result);

		EEnum m = enumOf(probe, "m");
		EEnum m2 = enumOf(probe, "m2");
		assertThat(m.getELiterals()).extracting(EEnumLiteral::getLiteral).containsExactly("sad", "ok", "happy");
		if (JpaTestSupport.isPostgres()) {
			// one database type, one EEnum, named after the type
			assertThat(m2).isSameAs(m);
			assertThat(m.getName()).isEqualTo("Mood");
			EEnum weird = enumOf(probe, "w");
			assertThat(weird.getName()).isEqualTo("WeirdMood");
			assertThat(weird.getELiterals()).extracting(EEnumLiteral::getLiteral).containsExactly("a'b", "c");
		} else {
			// an inline enumeration belongs to its column
			assertThat(m2).isNotSameAs(m);
			assertThat(m2.getELiterals()).extracting(EEnumLiteral::getLiteral).containsExactly("sad", "ok", "happy");
		}
	}

	@Test
	void aBooleanEmulationKeepsItsTypeAndIsReported() throws SQLException {
		ParseResult result = parse();
		EClass probe = probe(result);

		assertThat(enumOf(probe, "yn").getELiterals()).extracting(EEnumLiteral::getLiteral).containsExactly("Y", "N");
		assertThat(typeOf(probe, "fl")).isEqualTo(EcorePackage.Literals.ESHORT_OBJECT);
		for (String column : List.of(".yn'", ".fl'")) {
			assertThat(result.diagnostics()).anySatisfy(d -> {
				assertThat(d.getSeverity()).isEqualTo(Diagnostic.INFO);
				assertThat(d.getMessage()).containsIgnoringCase(column).contains("boolean emulation");
			});
		}
	}

	@Test
	void anUnrecognisedCheckLeavesTheColumnAlone() throws SQLException {
		ParseResult result = parse();
		EClass probe = probe(result);

		assertThat(typeOf(probe, "both2")).as("IN … AND …: not certain").isEqualTo(EcorePackage.Literals.ESTRING);
		assertThat(typeOf(probe, "rng")).isEqualTo(EcorePackage.Literals.EINTEGER_OBJECT);
		assertThat(result.isSuccess()).as("diagnostics: %s", result.diagnostics()).isTrue();
		assertThat(Diagnostician.INSTANCE.validate(result.ePackages().get(0)).getSeverity())
				.isLessThan(Diagnostic.ERROR);
	}

	private ParseResult parse() throws SQLException {
		return DatabaseEcoreParser.parse(dataSource(), ParserSettings.of("vendor", "http://test"));
	}

	private static EClass probe(ParseResult result) {
		EPackage ePackage = result.ePackages().get(0);
		EClassifier probe = ePackage.getEClassifier("Probe");
		assertThat(probe).as("classes: %s", ePackage.getEClassifiers()).isInstanceOf(EClass.class);
		return (EClass) probe;
	}

	private static EClassifier typeOf(EClass eClass, String feature) {
		assertThat(eClass.getEStructuralFeature(feature)).as("feature %s", feature).isNotNull();
		return eClass.getEStructuralFeature(feature).getEType();
	}

	private static EEnum enumOf(EClass eClass, String feature) {
		EClassifier type = typeOf(eClass, feature);
		assertThat(type).as("type of %s", feature).isInstanceOf(EEnum.class);
		return (EEnum) type;
	}

	private Connection connection() throws SQLException {
		return DriverManager.getConnection(url, user, password);
	}

	/** A plain DriverManager data source — the parser only asks for connections. */
	private DataSource dataSource() {
		return (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { DataSource.class },
				(proxy, method, args) -> {
					if ("getConnection".equals(method.getName())) {
						return connection();
					}
					throw new UnsupportedOperationException(method.getName());
				});
	}
}
