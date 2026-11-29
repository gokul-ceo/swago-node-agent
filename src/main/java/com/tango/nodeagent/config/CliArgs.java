package com.tango.nodeagent.config;

public record CliArgs(
        String command,
        String subcommand,
        String subcommandArg,
        boolean help,
        boolean version,
        boolean debug,
        boolean systemScope,
        String configPath,
        String nodeName,
        Integer maxConcurrency,
        String tokenFile,
        String runtimeType,
        String runtimeUrl,
        String hardwareProbe,
        Integer heartbeatIntervalSeconds,
        String logLevel
) {
    public static CliArgs parse(String[] args) {
        String command = "start";
        String subcommand = null;
        String subcommandArg = null;
        boolean help = false;
        boolean version = false;
        boolean debug = false;
        boolean systemScope = false;
        String configPath = null;
        String nodeName = null;
        Integer maxConcurrency = null;
        String tokenFile = null;
        String runtimeType = null;
        String runtimeUrl = null;
        String hardwareProbe = null;
        Integer heartbeatIntervalSeconds = null;
        String logLevel = null;

        int i = 0;
        if (args.length > 0 && !args[0].startsWith("-")) {
            String first = args[0].trim().toLowerCase();
            switch (first) {
                case "start", "connect" -> {
                    command = "start";
                    i = 1;
                    if (i < args.length && "debug".equalsIgnoreCase(args[i].trim())) {
                        debug = true;
                        i++;
                    }
                }
                case "debug" -> {
                    command = "start";
                    debug = true;
                    i = 1;
                }
                case "config" -> {
                    command = "config";
                    i = 1;
                    if (i < args.length && !args[i].startsWith("-")) {
                        subcommand = args[i++].trim().toLowerCase();
                        if ("add-authtoken".equals(subcommand) && i < args.length && !args[i].startsWith("-")) {
                            subcommandArg = args[i++];
                        }
                    }
                }
                case "service" -> {
                    command = "service";
                    i = 1;
                    if (i < args.length && !args[i].startsWith("-")) {
                        subcommand = args[i++].trim().toLowerCase();
                    }
                }
                case "version" -> {
                    command = "version";
                    version = true;
                    i = 1;
                }
                case "help" -> {
                    command = "help";
                    help = true;
                    i = 1;
                }
                default -> throw new ConfigException("unexpected positional argument: " + args[0] + " (use --help for usage)");
            }
        }

        for (; i < args.length; i++) {
            String raw = args[i];
            if (raw.equals("-h") || raw.equals("--help")) {
                help = true;
                continue;
            }
            if (raw.equals("-v") || raw.equals("--version")) {
                version = true;
                continue;
            }
            if (raw.equals("-D") || raw.equals("--debug")) {
                debug = true;
                continue;
            }
            if (raw.equals("--system")) {
                systemScope = true;
                continue;
            }
            if ("debug".equalsIgnoreCase(raw.trim())) {
                debug = true;
                continue;
            }

            String flag;
            String value;
            int eq = raw.indexOf('=');
            if (eq > 0 && raw.startsWith("-")) {
                flag = raw.substring(0, eq);
                value = raw.substring(eq + 1);
            } else if (raw.startsWith("-")) {
                flag = raw;
                if (i + 1 >= args.length) {
                    throw new ConfigException("missing value for flag " + flag);
                }
                value = args[++i];
            } else {
                throw new ConfigException("unexpected positional argument: " + raw + " (use --help for usage)");
            }

            switch (flag) {
                case "-c", "--config" -> configPath = value;
                case "--node-name" -> nodeName = value;
                case "--max-concurrency" -> maxConcurrency = parseInt(flag, value);
                case "--token-file" -> tokenFile = value;
                case "--runtime-type" -> runtimeType = value;
                case "--runtime-url" -> runtimeUrl = value;
                case "--hardware-probe" -> hardwareProbe = value;
                case "--heartbeat-interval" -> heartbeatIntervalSeconds = parseInt(flag, value);
                case "--log-level" -> logLevel = value;
                case "--token" -> throw new ConfigException(
                        "--token flag is disabled to keep secrets out of shell history and process lists; "
                                + "use 'swago-gpu-agent config add-authtoken <token>', GPUPOOL_TOKEN env var, or --token-file <path>");
                default -> throw new ConfigException("unknown flag: " + flag + " (use --help for usage)");
            }
        }

        return new CliArgs(
                command,
                subcommand,
                subcommandArg,
                help,
                version,
                debug,
                systemScope,
                configPath,
                nodeName,
                maxConcurrency,
                tokenFile,
                runtimeType,
                runtimeUrl,
                hardwareProbe,
                heartbeatIntervalSeconds,
                logLevel
        );
    }

    private static int parseInt(String flag, String raw) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new ConfigException("invalid integer for " + flag + ": '" + raw + "'");
        }
    }

    public static String usage() {
        return """
                Usage:
                  swago-gpu-agent start [options]
                  swago-gpu-agent start -D
                  swago-gpu-agent debug [options]
                  swago-gpu-agent config add-authtoken <token> [--node-name <name>]
                  swago-gpu-agent config check
                  swago-gpu-agent service <install|uninstall|start|stop|restart|status> [--system]
                  swago-gpu-agent version

                Commands:
                  start                          Connect this GPU/CPU node and serve models
                  debug                          Start in debug mode with verbose logs
                  config add-authtoken <token>   Save API key to ~/.swago-gpu-agent/config.yaml
                  config check                   Validate saved configuration file
                  service install                Register and start as a background service (systemd / launchd / Task Scheduler)
                  service uninstall              Stop and remove the registered background service
                  service start|stop|restart     Control the registered background service
                  service status                 Show status of the registered background service
                  version                        Print CLI version

                Options:
                  -D, --debug                    Enable debug logs (logs are hidden by default)
                      --system                   Install/manage machine-wide boot service (requires sudo/Admin)
                  -c, --config <path>            Path to YAML config file (default: ~/.swago-gpu-agent/config.yaml)
                      --node-name <name>         Node name advertised to coordinator (env: GPUPOOL_NODE_NAME)
                      --max-concurrency <n>      Max concurrent inference requests (env: GPUPOOL_MAX_CONCURRENCY)
                      --token-file <path>        Path to chmod-600 file containing API key (env: GPUPOOL_TOKEN_FILE)
                      --runtime-type <type>      Local runtime: auto | ollama | openai_compat | docker (default: auto)
                      --runtime-url <url>        Local runtime base URL (env: GPUPOOL_RUNTIME_URL)
                      --hardware-probe <mode>    Hardware probe: auto | nvidia | cpu (default: auto)
                      --heartbeat-interval <s>   Heartbeat interval in seconds (env: GPUPOOL_HEARTBEAT_INTERVAL_SECONDS)
                      --log-level <level>        Log level: off | trace | debug | info | warn | error (default: off)
                  -v, --version                  Show version
                  -h, --help                     Show this help message
                """;
    }
}
