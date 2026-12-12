package dev.ragent.next.chat;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition;
import org.junit.jupiter.api.Test;

class ArchitectureBoundaryTests {

	@Test
	void businessPackagesAreAcyclicAndIdentityDoesNotDependOnChat() {
		JavaClasses classes = new ClassFileImporter()
			.withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
			.importPackages("dev.ragent.next");

		SlicesRuleDefinition.slices()
			.matching("dev.ragent.next.(*)..")
			.should().beFreeOfCycles()
			.check(classes);
		noClasses().that().resideInAPackage("..identity..").should().dependOnClassesThat()
			.resideInAPackage("..chat..")
			.check(classes);
		noClasses().that().resideInAPackage("..identity..").should().dependOnClassesThat()
			.resideInAPackage("..knowledge..")
			.check(classes);
		noClasses().that().resideInAPackage("..knowledge..").should().dependOnClassesThat()
			.resideInAPackage("..chat..")
			.check(classes);
		noClasses().that().resideInAPackage("..chat..").should().dependOnClassesThat()
			.resideInAPackage("..knowledge..")
			.check(classes);
		noClasses().should().dependOnClassesThat()
			.resideInAnyPackage("jakarta.persistence..", "org.hibernate..", "org.springframework.data.jpa..")
			.check(classes);
	}

}
