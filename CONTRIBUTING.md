# Contributing to swago-gpu-agent

Contributions are welcome!

## Prerequisites

- JDK 21+
- Apache Maven 3.9+

## Local Development

Run the test suite before opening a pull request:

```bash
mvn test
```

To build a shaded JAR locally:

```bash
mvn package -Dshaded.name=swago-gpu-agent
```

## Pull Request Checklist

- Keep changes focused and include unit tests for new behavior or bug fixes.
- Do not commit API keys, tokens, `config.yaml`, build artifacts (`target/`, `dist/`), or personal paths/hostnames.
- Ensure `mvn test` passes cleanly.
- Review [SECURITY.md](SECURITY.md) if your change touches authentication, configuration files, installers, or subprocess execution.
