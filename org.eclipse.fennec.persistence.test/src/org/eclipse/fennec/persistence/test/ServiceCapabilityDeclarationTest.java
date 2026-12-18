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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.Filter;
import org.osgi.framework.FrameworkUtil;
import org.osgi.framework.InvalidSyntaxException;
import org.osgi.framework.wiring.BundleRevision;
import org.osgi.resource.Capability;
import org.osgi.resource.Namespace;
import org.osgi.resource.Requirement;
import org.osgi.test.common.annotation.InjectBundleContext;

/**
 * The services the persistence bundles register programmatically through
 * {@code BundleContext.registerService} are declared as {@code osgi.service} capabilities
 * (issue #447).
 * <p>
 * DS generates the capability only for a component's own {@code @Component(service = …)}. A
 * repository, a {@code MongoDatabase} or a {@code JPAUnit} is registered by hand, so without
 * {@code @ServiceCapability} no bundle offers it, while the DS components that consume it require
 * it with {@code effective:=active}. A downstream workspace that resolves with
 * {@code -resolve.effective: active} then cannot resolve at all.
 * <p>
 * {@code test.bndrun} resolves with {@code -resolve.effective: active} as well, which shows that
 * the chain closes. That resolve needs one provider per requirement, though: a flavor that loses
 * its declaration while the other keeps it would still resolve. So this test asserts the
 * declarations per bundle, and checks the chain again over the bundles really installed.
 */
public class ServiceCapabilityDeclarationTest {

	/** {@code ServiceNamespace.SERVICE_NAMESPACE}; that package is not on the test's path. */
	private static final String SERVICE_NAMESPACE = "osgi.service";
	private static final String OBJECTCLASS = "objectClass";

	private static final Map<String, List<String>> DECLARED = Map.of(
			"org.eclipse.fennec.persistence.repository.mongo", List.of(
					"org.eclipse.fennec.persistence.repository.api.RepositoryService",
					"org.eclipse.fennec.persistence.repository.api.ReadRepository",
					"org.eclipse.fennec.persistence.repository.api.WriteRepository",
					"org.eclipse.fennec.persistence.repository.api.Repository"),
			"org.eclipse.fennec.persistence.repository.jpa", List.of(
					"org.eclipse.fennec.persistence.repository.api.RepositoryService",
					"org.eclipse.fennec.persistence.repository.api.ReadRepository",
					"org.eclipse.fennec.persistence.repository.api.WriteRepository",
					"org.eclipse.fennec.persistence.repository.api.Repository"),
			"org.eclipse.fennec.persistence.repository", List.of(
					"org.eclipse.fennec.persistence.repository.api.PreparedQuery"),
			"org.eclipse.fennec.persistence.mongo", List.of(
					"com.mongodb.client.MongoClient",
					"com.mongodb.client.MongoDatabase"),
			"org.eclipse.fennec.persistence.eclipselink", List.of(
					"org.eclipse.fennec.persistence.eclipselink.spi.JPAUnit",
					"jakarta.persistence.EntityManagerFactory",
					"org.eclipse.fennec.persistence.capabilities.CapabilityDeclaration"));

	@Test
	public void eachBundleDeclaresTheServicesItRegisters(@InjectBundleContext BundleContext ctx) {
		SoftAssertions softly = new SoftAssertions();
		for (String symbolicName : new TreeSet<>(DECLARED.keySet())) {
			Bundle bundle = bundle(ctx, symbolicName);
			softly.assertThat(bundle).as("bundle %s in the runtime", symbolicName).isNotNull();
			if (bundle == null) {
				continue;
			}
			Set<String> declared = new TreeSet<>();
			for (Capability capability : revision(bundle).getCapabilities(SERVICE_NAMESPACE)) {
				declared.addAll(objectClasses(capability));
			}
			softly.assertThat(declared).as("osgi.service capabilities of %s", symbolicName)
					.containsAll(DECLARED.get(symbolicName));
		}
		softly.assertAll();
	}

	@Test
	public void everyActiveServiceRequirementOfAPersistenceBundleHasAProvider(
			@InjectBundleContext BundleContext ctx) throws InvalidSyntaxException {
		List<Capability> offered = new ArrayList<>();
		for (Bundle bundle : ctx.getBundles()) {
			BundleRevision revision = revision(bundle);
			if (revision != null) {
				offered.addAll(revision.getCapabilities(SERVICE_NAMESPACE));
			}
		}

		List<String> unprovided = new ArrayList<>();
		int checked = 0;
		for (Bundle bundle : ctx.getBundles()) {
			String bsn = bundle.getSymbolicName();
			if (bsn == null || !bsn.startsWith("org.eclipse.fennec.persistence")
					|| bsn.startsWith("org.eclipse.fennec.persistence.test")
					|| bsn.startsWith("org.eclipse.fennec.persistence.tck")) {
				continue;
			}
			for (Requirement requirement : revision(bundle).getRequirements(SERVICE_NAMESPACE)) {
				if (!isMandatoryAndActive(requirement)) {
					continue;
				}
				checked++;
				Filter filter = FrameworkUtil.createFilter(
						requirement.getDirectives().get(Namespace.REQUIREMENT_FILTER_DIRECTIVE));
				if (offered.stream().noneMatch(c -> filter.matches(c.getAttributes()))) {
					unprovided.add(bsn + " requires " + filter);
				}
			}
		}
		assertThat(checked).as("active osgi.service requirements found").isPositive();
		assertThat(unprovided).as("active osgi.service requirements no installed bundle offers").isEmpty();
	}

	private static boolean isMandatoryAndActive(Requirement requirement) {
		Map<String, String> directives = requirement.getDirectives();
		return Namespace.EFFECTIVE_ACTIVE.equals(directives.get(Namespace.REQUIREMENT_EFFECTIVE_DIRECTIVE))
				&& !Namespace.RESOLUTION_OPTIONAL.equals(directives.get(Namespace.REQUIREMENT_RESOLUTION_DIRECTIVE))
				&& directives.containsKey(Namespace.REQUIREMENT_FILTER_DIRECTIVE);
	}

	private static List<String> objectClasses(Capability capability) {
		Object value = capability.getAttributes().get(OBJECTCLASS);
		if (value instanceof List<?> list) {
			return list.stream().map(String::valueOf).toList();
		}
		return value == null ? List.of() : List.of(String.valueOf(value));
	}

	private static BundleRevision revision(Bundle bundle) {
		return bundle.adapt(BundleRevision.class);
	}

	private static Bundle bundle(BundleContext ctx, String symbolicName) {
		for (Bundle candidate : ctx.getBundles()) {
			if (symbolicName.equals(candidate.getSymbolicName())) {
				return candidate;
			}
		}
		return null;
	}
}
