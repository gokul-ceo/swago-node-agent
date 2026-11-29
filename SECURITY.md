# Security Policy

## Reporting a Vulnerability

Please **do not** report security vulnerabilities through public GitHub issues.

Instead, report vulnerabilities privately via GitHub Security Advisories (**Security → Advisories → Report a vulnerability**) on this repository. Include:

- A clear description of the issue and affected version(s)
- Steps to reproduce or a minimal proof of concept
- Any suggested remediation if known

We will acknowledge receipt promptly and coordinate a fix before public disclosure.

## Security Best Practices for Node Operators

- **Use `wss://` in production**: Always connect to remote coordinators over TLS (`wss://`) so API keys and inference traffic are encrypted in transit.
- **Protect API keys**: Avoid passing tokens on the command line (`--token` is disabled by design). Use `swago-gpu-agent config add-authtoken <token>` (stored with `0600` owner-only permissions on Unix), `GPUPOOL_TOKEN`, or `--token-file` with `chmod 600`.
- **Never commit local config files**: Keep `config.yaml`, `.env`, and token files out of version control.
- **Verify release checksums**: `install.ps1` and `install.sh` verify SHA-256 checksums by default before extracting downloaded archives.
- **Keep runtimes loopback-bound**: Bind local Ollama or OpenAI-compatible servers to `127.0.0.1` rather than `0.0.0.0` unless explicitly firewalled.
