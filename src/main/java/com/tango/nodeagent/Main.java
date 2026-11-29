package com.tango.nodeagent;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import com.tango.nodeagent.adapters.DockerRuntimeAdapter;
import com.tango.nodeagent.adapters.OllamaAdapter;
import com.tango.nodeagent.adapters.OpenAiCompatAdapter;
import com.tango.nodeagent.config.AgentConfig;
import com.tango.nodeagent.config.CliArgs;
import com.tango.nodeagent.config.ConfigException;
import com.tango.nodeagent.config.ConfigLoader;
import com.tango.nodeagent.config.ConfigStore;
import com.tango.nodeagent.config.StartupValidator;
import com.tango.nodeagent.core.Connector;
import com.tango.nodeagent.core.Executor;
import com.tango.nodeagent.core.Heartbeat;
import com.tango.nodeagent.core.Protocol;
import com.tango.nodeagent.core.Registrar;
import com.tango.nodeagent.hardware.CpuOnlyProbe;
import com.tango.nodeagent.hardware.NvidiaProbe;
import com.tango.nodeagent.ports.HardwareProbe;
import com.tango.nodeagent.ports.RuntimeAdapter;
import com.tango.nodeagent.service.ServiceManager;
import com.tango.nodeagent.ui.StartupProgress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

public final class Main {

    private static final Logger LOG = LoggerFactory.getLogger(Main.class);

    private Main() {}

    public static void main(String[] args) {
        try {
            int exitCode = run(args);
            if (exitCode != 0) {
                System.exit(exitCode);
            }
        } catch (ConfigException e) {
            System.err.println("ERROR: " + e.getMessage());
            System.exit(1);
        } catch (Exception e) {
            System.err.println("ERROR: unexpected startup failure - " + e.getMessage());
            LOG.debug("Startup exception stack trace", e);
            System.exit(1);
        }
    }

    static int run(String[] args) {
        CliArgs cli = CliArgs.parse(args);
        if (cli.help()) {
            System.out.print(CliArgs.usage());
            return 0;
        }
        if (cli.version()) {
            System.out.println("swago-gpu-agent version " + Registrar.AGENT_VERSION);
            return 0;
        }
        if ("config".equals(cli.command())) {
            return runConfigCommand(cli);
        }
        if ("service".equals(cli.command())) {
            return runServiceCommand(cli);
        }

        AgentConfig config = ConfigLoader.load(cli);
        boolean verboseLogs = !"off".equalsIgnoreCase(config.logging().level());
        configureLogLevel(config.logging().level());

        StartupProgress progress = new StartupProgress(verboseLogs);
        progress.header(Registrar.AGENT_VERSION);

        progress.startStep("Validating configuration...");
        try {
            StartupValidator.validateStaticConfig(config);
            progress.succeed("Configuration ready (node: " + config.node().name() + ", concurrency: " + config.node().maxConcurrency() + ")");
        } catch (RuntimeException e) {
            progress.fail("Configuration invalid: " + e.getMessage());
            progress.close();
            throw e;
        }

        progress.startStep("Detecting hardware (GPU / CPU)...");
        HardwareProbe hardwareProbe;
        HardwareProbe.StaticFacts staticFacts;
        try {
            hardwareProbe = createHardwareProbe(config.hardware().probe());
            staticFacts = hardwareProbe.probeStatic();
            hardwareProbe.probeDynamic();
            String hwSummary = staticFacts.gpus() != null && !staticFacts.gpus().isEmpty()
                    ? hardwareProbe.name() + " (" + staticFacts.gpus().getFirst().name() + ", " + staticFacts.cpuCores() + " CPU cores)"
                    : hardwareProbe.name() + " (" + staticFacts.cpuCores() + " CPU cores)";
            progress.succeed("Hardware detected: " + hwSummary);
        } catch (HardwareProbe.ProbeException e) {
            progress.fail("Hardware probe failed: " + e.getMessage());
            progress.close();
            throw new ConfigException("hardware probe '" + config.hardware().probe() + "' failed - " + e.getMessage(), e);
        } catch (RuntimeException e) {
            progress.fail("Hardware probe failed: " + e.getMessage());
            progress.close();
            throw e;
        }

        progress.startStep("Checking local model runtime...");
        RuntimeAdapter runtimeAdapter;
        try {
            runtimeAdapter = createRuntimeAdapter(config);
            runtimeAdapter.healthCheck();
            progress.succeed("Local runtime ready: " + runtimeAdapter.type() + " (" + runtimeAdapter.baseUrl() + ")");
        } catch (RuntimeAdapter.RuntimeAdapterException e) {
            progress.fail("Local runtime unavailable: " + e.getMessage());
            progress.close();
            throw new ConfigException(e.getMessage(), e);
        } catch (RuntimeException e) {
            progress.fail("Local runtime check failed: " + e.getMessage());
            progress.close();
            throw e;
        }

        LOG.info("Starting node agent '{}' (runtime={} @ {}, probe={}, maxConcurrency={}, heartbeat={}s)",
                config.node().name(),
                runtimeAdapter.type(),
                runtimeAdapter.baseUrl(),
                hardwareProbe.name(),
                config.node().maxConcurrency(),
                config.heartbeat().intervalSeconds());

        AtomicReference<Connector> connectorRef = new AtomicReference<>();
        CountDownLatch shutdownLatch = new CountDownLatch(1);
        Protocol.MessageSender sender = msg -> {
            Connector c = connectorRef.get();
            return c != null && c.send(msg);
        };

        Registrar registrar = new Registrar(config, hardwareProbe, runtimeAdapter, sender);
        Executor executor = new Executor(
                config.node().maxConcurrency(),
                runtimeAdapter,
                registrar::resolveRuntimeRef,
                sender,
                () -> {
                    LOG.info("Drain completed and node is idle; disconnecting");
                    Connector c = connectorRef.get();
                    if (c != null) {
                        c.close();
                    }
                    shutdownLatch.countDown();
                }
        );
        Heartbeat heartbeat = new Heartbeat(
                config.heartbeat().intervalSeconds(),
                hardwareProbe,
                executor::activeRequests,
                () -> {
                    registrar.refreshModelsIfChanged();
                    LinkedHashSet<String> loaded = new LinkedHashSet<>();
                    for (String runtimeRef : runtimeAdapter.listLoadedModels()) {
                        loaded.add(registrar.resolveCanonicalId(runtimeRef));
                    }
                    return List.copyOf(loaded);
                },
                () -> {
                    if ("DRAINING".equalsIgnoreCase(executor.state())) {
                        return "DRAINING";
                    }
                    if (!registrar.hasModels() && runtimeAdapter.listLoadedModels().isEmpty()) {
                        return "DISABLED";
                    }
                    return "SERVING";
                },
                () -> {
                    Connector c = connectorRef.get();
                    return c != null && c.isConnected();
                },
                sender
        );

        progress.startStep("Connecting and registering node...");
        Connector connector = new Connector(
                config,
                () -> {
                    progress.updateStep("Discovering local models and registering...");
                    registrar.register();
                },
                envelope -> handleMessage(envelope, executor, heartbeat, sender, config, runtimeAdapter, hardwareProbe, progress),
                () -> {
                    LOG.info("Disconnected from coordinator; executor will keep draining active requests");
                    progress.info("Disconnected; waiting to reconnect...");
                },
                statusMsg -> {
                    if (statusMsg.startsWith("Reconnecting")) {
                        progress.startStep(statusMsg);
                    } else {
                        progress.fail(statusMsg);
                    }
                }
        );
        connectorRef.set(connector);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            LOG.info("Shutdown signal received, stopping node agent...");
            progress.info("Shutting down swago-gpu-agent...");
            heartbeat.close();
            executor.close();
            connector.close();
            progress.succeed("Node agent stopped");
            progress.close();
            shutdownLatch.countDown();
            LOG.info("Node agent stopped cleanly");
        }, "agent-shutdown"));

        connector.start();

        try {
            shutdownLatch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            progress.close();
        }
        return 0;
    }

    private static int runConfigCommand(CliArgs cli) {
        Path targetPath = cli.configPath() != null ? Path.of(cli.configPath()) : ConfigStore.defaultConfigPath();
        if (cli.subcommand() == null) {
            System.out.print(CliArgs.usage());
            return 1;
        }
        return switch (cli.subcommand()) {
            case "add-authtoken" -> {
                Path saved = ConfigStore.saveAuthtoken(
                        targetPath,
                        cli.subcommandArg(),
                        cli.nodeName(),
                        cli.runtimeType()
                );
                System.out.println("Authtoken saved to configuration file: " + saved);
                yield 0;
            }
            case "check" -> {
                AgentConfig cfg = ConfigLoader.load(cli, System.getenv(), targetPath);
                configureLogLevel(cfg.logging().level());
                StartupValidator.validateStaticConfig(cfg);
                System.out.println("Valid configuration file at " + targetPath);
                System.out.println("  node:        " + cfg.node().name() + " (max_concurrency=" + cfg.node().maxConcurrency() + ")");
                System.out.println("  runtime:     " + cfg.runtime().type());
                System.out.println("  hardware:    " + cfg.hardware().probe());
                yield 0;
            }
            default -> throw new ConfigException("unknown config subcommand: " + cli.subcommand() + " (expected: add-authtoken, check)");
        };
    }

    private static int runServiceCommand(CliArgs cli) {
        if (cli.subcommand() == null) {
            System.out.print(CliArgs.usage());
            return 1;
        }
        ServiceManager serviceManager = new ServiceManager();
        String output = switch (cli.subcommand()) {
            case "install" -> {
                Path configPath = cli.configPath() != null ? Path.of(cli.configPath()) : ConfigStore.defaultConfigPath();
                AgentConfig cfg = ConfigLoader.load(cli, System.getenv(), Files.isRegularFile(configPath) ? configPath : null);
                StartupValidator.validateStaticConfig(cfg);
                List<String> invocation = ServiceManager.resolveAgentInvocation(
                        Files.isRegularFile(configPath) ? configPath : null,
                        cli.debug()
                );
                yield serviceManager.install(invocation, cli.systemScope());
            }
            case "uninstall" -> serviceManager.uninstall(cli.systemScope());
            case "start" -> serviceManager.start(cli.systemScope());
            case "stop" -> serviceManager.stop(cli.systemScope());
            case "restart" -> serviceManager.restart(cli.systemScope());
            case "status" -> serviceManager.status(cli.systemScope());
            default -> throw new ConfigException(
                    "unknown service subcommand: " + cli.subcommand() + " (expected: install, uninstall, start, stop, restart, status)");
        };
        System.out.println(output);
        return 0;
    }

    public static void handleMessage(
            Protocol.Envelope envelope,
            Executor executor,
            Heartbeat heartbeat,
            Protocol.MessageSender sender
    ) {
        handleMessage(envelope, executor, heartbeat, sender, null, null, null, null);
    }

    public static void handleMessage(
            Protocol.Envelope envelope,
            Executor executor,
            Heartbeat heartbeat,
            Protocol.MessageSender sender,
            AgentConfig config,
            RuntimeAdapter runtimeAdapter,
            HardwareProbe hardwareProbe
    ) {
        handleMessage(envelope, executor, heartbeat, sender, config, runtimeAdapter, hardwareProbe, null);
    }

    public static void handleMessage(
            Protocol.Envelope envelope,
            Executor executor,
            Heartbeat heartbeat,
            Protocol.MessageSender sender,
            AgentConfig config,
            RuntimeAdapter runtimeAdapter,
            HardwareProbe hardwareProbe,
            StartupProgress progress
    ) {
        if (envelope == null || envelope.type() == null) {
            return;
        }
        try {
            switch (envelope.type()) {
                case "hello_ack" -> {
                    Protocol.HelloAckPayload ack = Protocol.decodePayload(envelope, Protocol.HelloAckPayload.class);
                    if (progress != null) {
                        progress.succeed("Connected and registered");
                    }
                    printSessionBanner(ack, config, runtimeAdapter, hardwareProbe);
                    if (heartbeat != null) {
                        heartbeat.startOrUpdate(ack.heartbeatIntervalS() > 0 ? ack.heartbeatIntervalS() : 5);
                        heartbeat.sendOnce();
                    }
                }
                case "run" -> {
                    Protocol.RunPayload run = Protocol.decodePayload(envelope, Protocol.RunPayload.class);
                    executor.submit(envelope.id(), run);
                }
                case "cancel" -> executor.cancel(envelope.id());
                case "drain" -> {
                    Protocol.DrainPayload drain = Protocol.decodePayload(envelope, Protocol.DrainPayload.class);
                    executor.startDrain(drain.disconnectWhenIdle());
                    if (heartbeat != null) {
                        heartbeat.sendOnce();
                    }
                }
                case "ping" -> sender.send(Protocol.envelope("pong", envelope.id(), Map.of()));
                case "error" -> {
                    Protocol.ErrorPayload err = Protocol.decodePayload(envelope, Protocol.ErrorPayload.class);
                    LOG.error("Coordinator error [{}]: {}", err.kind(), err.message());
                    if (progress != null) {
                        progress.fail("Coordinator error [" + err.kind() + "]: " + err.message());
                    }
                }
                default -> LOG.debug("Ignoring unhandled message type: {}", envelope.type());
            }
        } catch (Exception e) {
            LOG.warn("Failed to handle coordinator message '{}': {}", envelope.type(), e.getMessage());
        }
    }

    private static void printSessionBanner(
            Protocol.HelloAckPayload ack,
            AgentConfig config,
            RuntimeAdapter runtimeAdapter,
            HardwareProbe hardwareProbe
    ) {
        String modelsText = "none (DISABLED until a model is running)";
        if (runtimeAdapter != null) {
            try {
                List<String> models = runtimeAdapter.listModels().stream().map(RuntimeAdapter.RuntimeModel::runtimeRef).toList();
                if (!models.isEmpty()) {
                    modelsText = String.join(", ", models);
                }
            } catch (Exception ignored) {
            }
        }
        System.out.println();
        System.out.println("swago-gpu-agent (Ctrl+C to quit)");
        System.out.println();
        System.out.println("Session Status   online");
        System.out.println("Version          " + Registrar.AGENT_VERSION);
        if (config != null) {
            System.out.println("Node Name        " + config.node().name());
            System.out.println("Concurrency      " + config.node().maxConcurrency());
        }
        System.out.println("Node ID          " + ack.nodeId());
        if (ack.workspaceId() != null) {
            System.out.println("Workspace        " + ack.workspaceId());
        }
        if (hardwareProbe != null) {
            System.out.println("Hardware         " + hardwareProbe.name());
        }
        if (runtimeAdapter != null) {
            System.out.println("Runtime          " + runtimeAdapter.type() + " (" + runtimeAdapter.baseUrl() + ")");
        }
        System.out.println("Models           " + modelsText);
        System.out.println("Heartbeat        " + ack.heartbeatIntervalS() + "s");
        System.out.println();
    }

    static HardwareProbe createHardwareProbe(String mode) {
        return switch (mode) {
            case "nvidia" -> new NvidiaProbe();
            case "cpu" -> new CpuOnlyProbe();
            case "auto" -> {
                NvidiaProbe nvidia = new NvidiaProbe();
                if (nvidia.isAvailable()) {
                    yield nvidia;
                }
                LOG.info("No NVIDIA GPU detected via nvidia-smi; falling back to CPU-only probe");
                yield new CpuOnlyProbe();
            }
            default -> throw new ConfigException("unsupported hardware probe: " + mode);
        };
    }

    static RuntimeAdapter createRuntimeAdapter(AgentConfig config) {
        AgentConfig.RuntimeConfig rt = config.runtime();
        return switch (rt.type()) {
            case "ollama" -> new OllamaAdapter(rt.url(), rt.timeoutSeconds());
            case "openai_compat" -> new OpenAiCompatAdapter(rt.url(), rt.apiKey(), rt.timeoutSeconds());
            case "docker" -> new DockerRuntimeAdapter(rt.apiKey(), rt.timeoutSeconds());
            case "auto" -> DockerRuntimeAdapter.auto(rt.url(), rt.apiKey(), rt.timeoutSeconds());
            default -> throw new ConfigException("unsupported runtime type: " + rt.type());
        };
    }

    static void configureLogLevel(String levelName) {
        if (LoggerFactory.getILoggerFactory() instanceof LoggerContext context) {
            Level level = "OFF".equalsIgnoreCase(levelName)
                    ? Level.OFF
                    : Level.toLevel(levelName.toUpperCase(Locale.ROOT), Level.OFF);
            context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).setLevel(level);
        }
    }
}
