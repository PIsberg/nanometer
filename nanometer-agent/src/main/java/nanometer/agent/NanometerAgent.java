package nanometer.agent;

import nanometer.sampling.AdaptiveSampler;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.agent.builder.ResettableClassFileTransformer;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.matcher.ElementMatchers;
import org.jspecify.annotations.Nullable;
import se.deversity.vibetags.annotations.AICore;
import se.deversity.vibetags.annotations.AIPublicAPI;

import java.lang.instrument.Instrumentation;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Java Agent entrypoint supporting both -javaagent:nanometer.jar and dynamic attachment.
 */
@AICore(sensitivity = "High", note = "Java Agent entrypoint performing bytecode transformation")
@AIPublicAPI(reason = "Java Agent CLI and dynamic attach entrypoint")
public class NanometerAgent {

    /**
     * Set to {@code true} to print every failed transformation to {@code System.err}.
     * Transformation failures are otherwise silent, which once hid the agent instrumenting
     * nothing at all, so this is the supported way to diagnose an agent that records no spans.
     */
    private static final String DEBUG_PROPERTY = "nanometer.agent.debug";

    /**
     * Property naming packages to leave alone, comma separated, in addition to the built-in
     * exclusions. Only an include prefix was configurable before, so there was no way to instrument
     * a package while skipping a hot subpackage inside it.
     */
    private static final String EXCLUDE_PROPERTY = "nanometer.agent.exclude";

    /**
     * Types that would feed back into themselves or that the interceptor is built on. An
     * instrumented aggregator, for one, records a span for every span it aggregates. The packages
     * are listed, not covered by "nanometer", because the demo and test subjects live there too;
     * InternalPackagesTest fails when a new package is missing.
     */
    private static final List<String> INTERNAL = List.of(
            "nanometer.Nanometer", "nanometer.AgentLauncher",
            "nanometer.agent", "nanometer.anomaly", "nanometer.buffer", "nanometer.discovery",
            "nanometer.export", "nanometer.graph", "nanometer.json", "nanometer.model",
            "nanometer.profiling", "nanometer.sampling", "nanometer.server", "nanometer.shaded",
            "nanometer.storage", "nanometer.system", "nanometer.trace",
            "net.bytebuddy", "org.sqlite", "java", "jdk", "sun", "com.sun");

    /** Active installations by prefix, each with the action that undoes it. */
    private static final Map<String, Runnable> INSTALLED = new ConcurrentHashMap<>();

    public static void premain(@Nullable String agentArgs, Instrumentation inst) {
        installFromAgentArgs(agentArgs, inst);
    }

    public static void agentmain(@Nullable String agentArgs, Instrumentation inst) {
        installFromAgentArgs(agentArgs, inst);
    }

    private static void installFromAgentArgs(@Nullable String agentArgs, Instrumentation inst) {
        if (agentArgs == null || agentArgs.isBlank()) {
            // Instrumenting every loaded class records a span for every call in the process, its
            // dependencies included, which the ring buffer cannot absorb; the result is enormous
            // overhead and mostly-shed data. Refusing is more useful than doing that silently.
            System.err.println("[Nanometer] No package prefix given, so nothing will be instrumented. "
                    + "Pass one as an agent argument, for example "
                    + "-javaagent:nanometer.jar=com.example.order");
            return;
        }
        install(agentArgs, inst);
    }

    /**
     * Instruments every method in a package and its subpackages. Installing a package that is
     * already covered, by the same prefix or an enclosing one, changes nothing: a second transformer
     * would add a second span to every call.
     *
     * @param packagePrefix package or class to instrument; must not be blank
     * @throws IllegalArgumentException if {@code packagePrefix} is blank
     */
    public static synchronized void install(String packagePrefix, Instrumentation inst) {
        if (packagePrefix == null || packagePrefix.isBlank()) {
            throw new IllegalArgumentException(
                    "packagePrefix must name the package to instrument; matching every type "
                            + "instruments the whole process including its dependencies");
        }
        String prefix = packagePrefix.trim();
        if (INSTALLED.containsKey(prefix)) {
            return;
        }

        List<String> excluded = excludedPackages();
        // One ignore call: AgentBuilder.ignore replaces the matcher set before it, so a second call
        // for the user's exclusions used to switch the built-in ones off.
        AgentBuilder.Identified.Extendable matched = new AgentBuilder.Default()
                // The JVM refuses to retransform a loaded class into a different shape. Byte Buddy's
                // default strategy may change it, which left uninstall unable to change it back.
                .disableClassFormatChanges()
                .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                .with(transformationListener())
                .ignore((type, classLoader, module, classBeingRedefined, protectionDomain) ->
                        isInternal(type.getName()) || isInAny(type.getName(), excluded))
                .type((type, classLoader, module, classBeingRedefined, protectionDomain) ->
                        isResponsible(prefix, type.getName()))
                // Advice inlines the instrumentation into the target method. Unlike MethodDelegation
                // with @SuperCall it generates no auxiliary classes, so it needs no reflective class
                // injection into the target's class loader. That injection is unavailable on a modern
                // JVM and used to make every transformation fail silently.
                .transform((builder, type, classLoader, module, protectionDomain) ->
                        builder.visit(Advice.to(AutoMetricInterceptor.class)
                                .on(ElementMatchers.isMethod()
                                        .and(ElementMatchers.not(ElementMatchers.isAbstract()))
                                        .and(ElementMatchers.not(ElementMatchers.isNative()))
                                        .and(ElementMatchers.not(ElementMatchers.isSynthetic()))
                                        .and(ElementMatchers.not(ElementMatchers.isTypeInitializer()))
                                        .and(ElementMatchers.not(ElementMatchers.isConstructor())))));

        // Registered first, because isResponsible is consulted while installOn is still running.
        INSTALLED.put(prefix, () -> { });
        try {
            ResettableClassFileTransformer transformer = matched.installOn(inst);
            INSTALLED.put(prefix, () -> transformer.reset(inst, AgentBuilder.RedefinitionStrategy.RETRANSFORMATION));
        } catch (RuntimeException | Error e) {
            INSTALLED.remove(prefix);
            throw e;
        }
    }

    /** Whether {@link #install} is in effect for exactly this prefix. */
    public static boolean isInstalled(String packagePrefix) {
        return INSTALLED.containsKey(packagePrefix.trim());
    }

    /** Restores the original bytecode of a package given to {@link #install}; otherwise a no-op. */
    public static synchronized void uninstall(String packagePrefix) {
        // Removed before the reset retransforms the classes, so that an installation of a package
        // inside this one takes them over.
        Runnable reset = INSTALLED.remove(packagePrefix.trim());
        if (reset != null) {
            reset.run();
        }
    }

    /**
     * Whether the installation for {@code prefix} is the one that instruments {@code typeName}. When
     * several prefixes cover a type they enclose each other, and the outermost one takes it.
     */
    private static boolean isResponsible(String prefix, String typeName) {
        if (!AdaptiveSampler.isInPackage(typeName, prefix)) {
            return false;
        }
        for (String other : INSTALLED.keySet()) {
            if (other.length() < prefix.length() && AdaptiveSampler.isInPackage(typeName, other)) {
                return false;
            }
        }
        return true;
    }

    static boolean isInternal(String typeName) {
        return isInAny(typeName, INTERNAL);
    }

    private static boolean isInAny(String typeName, List<String> packages) {
        for (String candidate : packages) {
            if (AdaptiveSampler.isInPackage(typeName, candidate)) {
                return true;
            }
        }
        return false;
    }

    /** User-supplied exclusions, layered on top of the built-in ignore list. */
    private static List<String> excludedPackages() {
        return Arrays.stream(System.getProperty(EXCLUDE_PROPERTY, "").split(","))
                .map(String::trim)
                .filter(prefix -> !prefix.isEmpty())
                .toList();
    }

    private static AgentBuilder.Listener transformationListener() {
        return Boolean.getBoolean(DEBUG_PROPERTY)
                ? AgentBuilder.Listener.StreamWriting.toSystemError()
                : AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly();
    }
}
