package nanometer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/** The argument string of {@code -javaagent}; ShadedAgentIT covers what the agent then does. */
public class AgentLauncherTest {

    @Test
    public void aPackageAloneIsEnough() {
        AgentLauncher.Arguments arguments = new AgentLauncher.Arguments("com.example");
        assertEquals("com.example", arguments.packagePrefix);
        assertEquals(9090, arguments.port);
        assertTrue(arguments.dashboard);
    }

    @Test
    public void everythingCanBeNamed() {
        AgentLauncher.Arguments arguments =
                new AgentLauncher.Arguments("package=com.example, port=0, dashboard=false");
        assertEquals("com.example", arguments.packagePrefix);
        assertEquals(0, arguments.port);
        assertFalse(arguments.dashboard);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"port=9090", "com.a,com.b", "com.a,port=http", "com.a,port=70000", "com.a,prot=1"})
    public void aMistakeIsRefusedButNeverStopsTheHost(String text) {
        assertThrows(IllegalArgumentException.class, () -> new AgentLauncher.Arguments(text));
        assertDoesNotThrow(() -> AgentLauncher.premain(text, null));
        assertNull(Nanometer.getBuffer());
    }
}
