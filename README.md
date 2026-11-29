# swago-gpu-agent

Standalone GPU/CPU node agent CLI with an `ngrok`-style workflow. No Java installation required on target machines — each platform bundle includes a minimal embedded runtime (~40 MB).

## One-Line Install (Any Environment)

### Windows (PowerShell)
From your coordinator server:
```powershell
irm http://<coordinator-host>:8080/install.ps1 | iex
```
Or from GitHub Releases:
```powershell
$env:SWAGO_GITHUB_REPO = "gokul-ceo/swago-node-agent"
irm "https://raw.githubusercontent.com/gokul-ceo/swago-node-agent/main/install.ps1" | iex
```

### macOS (Apple Silicon & Intel) and Linux (x64 & arm64)
From your coordinator server:
```bash
curl -fsSL http://<coordinator-host>:8080/install.sh | sh
```
Or from GitHub Releases:
```bash
curl -fsSL "https://raw.githubusercontent.com/gokul-ceo/swago-node-agent/main/install.sh" | SWAGO_GITHUB_REPO="gokul-ceo/swago-node-agent" sh
```

### Docker (Any OS)
```bash
docker build -t swago-gpu-agent .
docker run --rm --network host \
  -e GPUPOOL_TOKEN=<YOUR_API_KEY> \
  -e GPUPOOL_COORDINATOR_URL=ws://localhost:8080/ws \
  swago-gpu-agent start
```

## Quick Start (ngrok-style)

1. Save your API key once (`~/.swago-gpu-agent/config.yaml`):
   ```bash
   swago-gpu-agent config add-authtoken <YOUR_API_KEY>
   swago-gpu-agent config check
   ```
2. Start serving local Ollama / Docker / OpenAI-compatible models (logs are hidden by default):
   ```bash
   swago-gpu-agent start
   ```
   To run with verbose debug logs:
   ```bash
   swago-gpu-agent start -D
   ```

## CLI Commands

| Command | Description |
| --- | --- |
| `swago-gpu-agent config add-authtoken <token> [--node-name <name>]` | Save API key to `~/.swago-gpu-agent/config.yaml` |
| `swago-gpu-agent config check` | Validate saved config |
| `swago-gpu-agent start [options]` | Connect node and serve models (quiet by default) |
| `swago-gpu-agent start -D` / `swago-gpu-agent debug` | Start with debug logs enabled |
| `swago-gpu-agent service install [--system]` | Register and start as a background service (systemd / launchd / Task Scheduler) |
| `swago-gpu-agent service status\|start\|stop\|restart\|uninstall [--system]` | Manage the registered background service |
| `swago-gpu-agent version` | Print CLI version |

## Run as a System Service

After saving your API key with `swago-gpu-agent config add-authtoken <YOUR_API_KEY>`, register the agent to run automatically in the background on any OS:

```bash
# Register and start for the current user (no sudo/Admin required)
swago-gpu-agent service install

# Check status, restart, stop, or remove
swago-gpu-agent service status
swago-gpu-agent service restart
swago-gpu-agent service stop
swago-gpu-agent service uninstall
```

Pass `--system` (with `sudo` on Linux/macOS or an Administrator terminal on Windows) to install a machine-wide boot service:
- **Linux**: `systemd` user unit (`~/.config/systemd/user/swago-gpu-agent.service`) or system unit (`/etc/systemd/system/swago-gpu-agent.service`)
- **macOS**: `launchd` LaunchAgent (`~/Library/LaunchAgents/com.swago.gpu-agent.plist`) or LaunchDaemon (`/Library/LaunchDaemons/com.swago.gpu-agent.plist`)
- **Windows**: Task Scheduler background task (`SwagoGpuAgent`) with auto-restart on failure (logon trigger by default, or boot trigger with `--system`)

## Building Distributable Packages

### Local build (current OS/arch)
- Windows: `.\build-cli.ps1` -> produces `dist/swago-gpu-agent-windows-x64.zip` (+ `.sha256`) and `dist/swago-gpu-agent/swago-gpu-agent.exe`
- macOS / Linux: `./build-cli.sh` -> produces `dist/swago-gpu-agent-<darwin|linux>-<arm64|x64>.tar.gz` (+ `.sha256`)

### Automated cross-platform releases (Windows, macOS arm64/x64, Linux x64/arm64)
Push a version tag (e.g. `git tag v0.1.0 && git push origin v0.1.0`) to trigger `.github/workflows/release-cli.yml`, which builds all 5 native bundles and publishes them to GitHub Releases along with `install.ps1`, `install.sh`, and `SHA256SUMS.txt`.

## Configuration Precedence

```text
CLI flags  >  environment variables  >  ~/.swago-gpu-agent/config.yaml  >  built-in defaults
```

## Security

- Credentials saved with `config add-authtoken` are written to `~/.swago-gpu-agent/config.yaml` with owner-only permissions (`0700` directory / `0600` file on Unix) and are redacted in logs and `toString()` output.
- The `--token` CLI flag is intentionally disabled so secrets do not leak into shell history or process lists.
- Install scripts (`install.ps1` and `install.sh`) verify SHA-256 checksums before installation.
- Always use `wss://` when connecting to a remote coordinator. See [SECURITY.md](SECURITY.md) for responsible disclosure and hardening details.

## License

Licensed under the [MIT License](LICENSE).
