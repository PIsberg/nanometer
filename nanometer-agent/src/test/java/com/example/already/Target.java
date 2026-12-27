package com.example.already;

/** Instrumentation subject for NanometerAgentInstallTest; one package per scenario. */
public class Target {
    private static final String ANSWER = String.valueOf("called");

    public String call() {
        return ANSWER;
    }
}
