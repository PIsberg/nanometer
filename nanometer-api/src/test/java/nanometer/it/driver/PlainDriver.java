package nanometer.it.driver;

import nanometer.it.subject.AgentTarget;

/** An application that knows nothing of Nanometer: it does its work and returns from main. */
public final class PlainDriver {

    private PlainDriver() {
    }

    public static void main(String[] args) {
        new AgentTarget().parent();
    }
}
