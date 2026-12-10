package dev.ragent.next.chat;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;

class ArchitectureBoundaryTests {

	@Test
	void identityDoesNotDependOnChatAndPersistenceIsNotJpa() {
		JavaClasses classes = new ClassFileImporter().importPackages("dev.ragent.next");

		noClasses().that().resideInAPackage("..identity..").should().dependOnClassesThat()
			.resideInAPackage("..chat..")
			.check(classes);
		noClasses().should().dependOnClassesThat()
			.resideInAnyPackage("jakarta.persistence..", "org.hibernate..", "org.springframework.data.jpa..")
			.check(classes);
	}

}
