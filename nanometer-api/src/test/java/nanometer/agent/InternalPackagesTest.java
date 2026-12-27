package nanometer.agent;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Lives in this module because it is the one that sees the classes of all the others. */
public class InternalPackagesTest {

    @Test
    public void theAgentLeavesEveryClassOfNanometerAlone() {
        List<String> shipped = new ClassFileImporter()
                .withImportOption(new ImportOption.DoNotIncludeTests())
                .importPackages("nanometer").stream()
                .map(JavaClass::getName)
                .filter(name -> !name.startsWith("nanometer.demo.") && !name.endsWith("package-info"))
                .toList();

        assertTrue(shipped.contains("nanometer.storage.OtlpSink"), "other modules are missing: " + shipped);
        assertEquals(List.of(), shipped.stream().filter(name -> !NanometerAgent.isInternal(name)).toList(),
                "add the package to NanometerAgent.INTERNAL, or instrumenting \"nanometer\" records the recorder");
    }
}
