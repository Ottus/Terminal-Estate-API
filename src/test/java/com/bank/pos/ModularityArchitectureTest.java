package com.bank.pos;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.fields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModularityArchitectureTest {

    private static final JavaClasses MAIN_CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.bank.pos");

    @Test
    void modulithModulesAreValidAndAcyclic() {
        ApplicationModules.of(PosEstateApplication.class).verify();
    }

    @Test
    void mustNotDependOnOtherModulesInternalPackages() {
        noClasses()
                .that(new DescribedPredicate<>("reside in a com.bank.pos module") {
                    @Override
                    public boolean test(JavaClass javaClass) {
                        return extractModuleName(javaClass.getPackageName()).isPresent();
                    }
                })
                .should(new ArchCondition<>("not depend on another module's internal package") {
                    @Override
                    public void check(JavaClass sourceClass, ConditionEvents events) {
                        String sourceModule = extractModuleName(sourceClass.getPackageName()).orElseThrow();
                        for (Dependency dep : sourceClass.getDirectDependenciesFromSelf()) {
                            String targetPkg = dep.getTargetClass().getPackageName();
                            Optional<String> targetModule = extractModuleName(targetPkg);
                            if (targetModule.isPresent()
                                    && !targetModule.get().equals(sourceModule)
                                    && (targetPkg.equals("com.bank.pos." + targetModule.get() + ".internal")
                                    || targetPkg.startsWith("com.bank.pos." + targetModule.get() + ".internal."))) {
                                events.add(SimpleConditionEvent.violated(
                                        sourceClass,
                                        sourceClass.getName() + " illegally depends on " + dep.getTargetClass().getName()));
                            }
                        }
                    }
                })
                .allowEmptyShould(true)
                .check(MAIN_CLASSES);
    }

    @Test
    void noInsecureRandomAndNoH2() throws IOException {
        noClasses()
                .should().dependOnClassesThat().haveFullyQualifiedName("java.util.Random")
                .allowEmptyShould(true)
                .check(MAIN_CLASSES);

        fields()
                .that().areDeclaredInClassesThat().resideInAnyPackage("com.bank.pos.journal..")
                .should().notHaveRawType(float.class)
                .andShould().notHaveRawType(double.class)
                .andShould().notHaveRawType(Float.class)
                .andShould().notHaveRawType(Double.class)
                .allowEmptyShould(true)
                .check(MAIN_CLASSES);

        String pom = Files.readString(Path.of("pom.xml")).toLowerCase(Locale.ROOT);
        assertThat(pom).doesNotContain("h2database").doesNotContain("<artifactid>h2</artifactid>");
        assertThatThrownBy(() -> Class.forName("org.h2.Driver"))
                .isInstanceOf(ClassNotFoundException.class);
    }

    private static Optional<String> extractModuleName(String packageName) {
        String prefix = "com.bank.pos.";
        if (!packageName.startsWith(prefix)) {
            return Optional.empty();
        }
        String rest = packageName.substring(prefix.length());
        if (rest.isBlank()) {
            return Optional.empty();
        }
        int dot = rest.indexOf('.');
        return Optional.of(dot < 0 ? rest : rest.substring(0, dot));
    }
}
