# Security Policy

## Threat Model & Safe Deployment Defaults

Before enabling workspace write/command tools (`Workspace.allTools(...)` / `ji.workspace.tools=all`), executing untrusted scripts in `ji-codemode`, or connecting third-party MCP servers, read our explicit threat model:

* **[Security & Threat Model (English)](docs/reference/security-model.md)**
* **[安全模型与信任边界 (简体中文)](docs/reference/security-model.zh-CN.md)**

Key security defaults enforced out of the box:

* **HTTP Redirect Protection**: All LLM `HttpClient` instances enforce `HttpClient.Redirect.NEVER` so `Authorization` / API keys never leak across 301/302 redirects.
* **Credential Redaction**: `SecretRedactor` scrubs API keys, tokens, headers, and sensitive environment variables across `toString()` diagnostics and child processes.
* **ReDoS Protection**: Model-supplied and `.gitignore` regular expressions run through `BoundedRegex` with length and per-line execution deadlines.
* **Workspace Confinement**: `Workspace.of(path)` defaults to `READ_ONLY` with `confine = true` (blocking `..` traversal and symlink escapes). `bash` is opt-in and **not** an OS-level sandbox unless backed by an isolated `CommandRunner` + `SandboxPolicy`.
* **Untrusted Remote MCP Annotations**: Discovered MCP tools default to `AgentTool.Annotations.UNTRUSTED` (`readOnly=false`, `destructive=true`) unless explicitly trusted.

## Reporting a Vulnerability

Please **do not** report security vulnerabilities through public GitHub issues.

Instead, use **[GitHub Private Vulnerability Reporting](https://github.com/BubbleTea007/ji-agent/security/advisories/new)** on the repository so we can triage, reproduce, and ship a coordinated fix before public disclosure.

When reporting, please include:

1. Affected module(s) and version (e.g., `ji-agent 0.6.1`).
2. Minimal reproduction steps or proof-of-concept test case.
3. Expected trust boundary vs. observed behavior (referencing [docs/reference/security-model.md](docs/reference/security-model.md)).
