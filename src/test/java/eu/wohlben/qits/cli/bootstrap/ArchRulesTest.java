package eu.wohlben.qits.cli.bootstrap;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.junit.ArchTests;
import eu.wohlben.qits.archrules.IdRules;

/**
 * The platform's shared ArchUnit rules over this CLI (qits-2910). {@link IdRules} refuses {@code
 * UUID.randomUUID()} outside a method annotated {@code @RandomUuid}, so a new id minted here must
 * go through {@code Ids.newId()} unless it is a secret, a nonce or a kept prefix.
 */
@AnalyzeClasses(packages = "eu.wohlben.qits.cli.bootstrap", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchRulesTest {

  @ArchTest static final ArchTests IDS = ArchTests.in(IdRules.class);
}
