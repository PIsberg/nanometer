package nanometer.it.driver;

import nanometer.it.subject.AgentTarget;

/**
 * Drives {@link AgentTarget} inside a JVM forked by {@code ShadedAgentIT} and prints what the
 * agent recorded, so the parent process can assert on it.
 *
 * <p>This class is intentionally outside {@code nanometer.it.subject}, the package the agent is
 * told to instrument. Keeping the driver uninstrumented is what makes
 * {@link AgentTarget#parent()} the outermost span.
 */
public final class AgentDriver {

    private AgentDriver() {
    }

    public static void main(String[] args) throws Exception {
        AgentTarget target = new AgentTarget();
        target.parent();
        try {
            target.boom();
        } catch (IllegalStateException expected) {
            // recorded by the agent as an exceptional exit
        }

        RecordedEvents.print();
    }
}
