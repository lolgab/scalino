// Zed extension for scalino-lsp (scalino's JVM-free Scala LSP; see /README.md and /docs/findings.md
// "JVM-free language server (LSP)"). Defines its own "Scala (scalino)" language/grammar
// (languages/scala/, copied from https://github.com/scalameta/metals-zed, see
// languages/scala/NOTICE), named differently from metals-zed's "Scala" and scoped to `.scala`
// only (not `.sbt`/`.sc`/`.mill`) so the two never collide; see extension.toml. Registers
// `scalino-lsp` as its only language server.
//
// No auto-download: scalino-lsp is this repo's dist/ build output (build/08-build-scalino-lsp.sh,
// or a release tarball). Resolved like any manually installed LSP binary in Zed: on PATH
// (`worktree.which`), or via `lsp.scalino-lsp.binary.path` in settings.json.
//
// The "scalino" debug adapter is `scalino debug --dap` (cli/Debug.scala): it builds the program a
// debug scenario names, then hands over to lldb-dap. Its configuration is documented in
// debug_adapter_schemas/scalino.json.

use zed_extension_api::{
    self as zed, serde_json, settings::LspSettings, DebugAdapterBinary, DebugConfig, DebugRequest,
    DebugScenario, DebugTaskDefinition, Result, StartDebuggingRequestArguments,
    StartDebuggingRequestArgumentsRequest,
};

const SERVER_ID: &str = "scalino-lsp";
const ADAPTER: &str = "scalino";

struct ScalinoLspExtension;

impl zed::Extension for ScalinoLspExtension {
    fn new() -> Self {
        Self
    }

    fn language_server_command(
        &mut self,
        _language_server_id: &zed::LanguageServerId,
        worktree: &zed::Worktree,
    ) -> Result<zed::Command> {
        let binary_settings =
            LspSettings::for_worktree(SERVER_ID, worktree).ok().and_then(|s| s.binary);

        let path = binary_settings
            .as_ref()
            .and_then(|b| b.path.clone())
            .or_else(|| worktree.which(SERVER_ID))
            .ok_or_else(|| {
                format!(
                    "{SERVER_ID} not found on PATH -- build it (build/08-build-scalino-lsp.sh, \
                     or use a release tarball's dist/{SERVER_ID}) and either add dist/ to PATH \
                     or set `lsp.{SERVER_ID}.binary.path` in settings.json"
                )
            })?;

        let args = binary_settings
            .as_ref()
            .and_then(|b| b.arguments.clone())
            .unwrap_or_else(|| vec!["-stdio".to_string()]);

        let mut env = worktree.shell_env();
        if let Some(extra_env) = binary_settings.and_then(|b| b.env) {
            env.extend(extra_env);
        }

        Ok(zed::Command {
            command: path,
            args,
            env,
        })
    }

    fn language_server_initialization_options(
        &mut self,
        _language_server_id: &zed::LanguageServerId,
        worktree: &zed::Worktree,
    ) -> Result<Option<zed::serde_json::Value>> {
        Ok(LspSettings::for_worktree(SERVER_ID, worktree)
            .ok()
            .and_then(|s| s.initialization_options))
    }

    fn get_dap_binary(
        &mut self,
        _adapter_name: String,
        config: DebugTaskDefinition,
        user_provided_debug_adapter_path: Option<String>,
        worktree: &zed::Worktree,
    ) -> Result<DebugAdapterBinary, String> {
        let scalino = user_provided_debug_adapter_path
            .or_else(|| worktree.which("scalino"))
            .ok_or_else(|| "scalino not found on PATH".to_string())?;
        let mut configuration: serde_json::Value = serde_json::from_str(&config.config)
            .map_err(|e| format!("invalid debug configuration: {e}"))?;
        // The project is the worktree's unless the scenario says otherwise
        let cwd = match configuration.get("cwd").and_then(|c| c.as_str()) {
            Some(cwd) => cwd.to_string(),
            None => {
                let root = worktree.root_path();
                if let Some(object) = configuration.as_object_mut() {
                    object.insert("cwd".into(), serde_json::Value::String(root.clone()));
                }
                root
            }
        };
        let request = self.dap_request_kind(ADAPTER.into(), configuration.clone())?;
        Ok(DebugAdapterBinary {
            command: Some(scalino),
            arguments: vec!["debug".into(), "--dap".into()],
            envs: worktree.shell_env(),
            cwd: Some(cwd),
            connection: None,
            request_args: StartDebuggingRequestArguments {
                configuration: configuration.to_string(),
                request,
            },
        })
    }

    fn dap_request_kind(
        &mut self,
        _adapter_name: String,
        config: serde_json::Value,
    ) -> Result<StartDebuggingRequestArgumentsRequest, String> {
        match config.get("request").and_then(|r| r.as_str()) {
            Some("launch") | None => Ok(StartDebuggingRequestArgumentsRequest::Launch),
            Some("attach") => Ok(StartDebuggingRequestArgumentsRequest::Attach),
            Some(other) => Err(format!("unknown request kind {other:?}")),
        }
    }

    // The "new session" dialog: the program is what scalino builds, a source
    // file or a directory, and the arguments go to the program.
    fn dap_config_to_scenario(&mut self, config: DebugConfig) -> Result<DebugScenario, String> {
        let DebugRequest::Launch(launch) = config.request else {
            return Err("scalino can only launch programs, use lldb to attach".into());
        };
        let mut configuration = serde_json::json!({
            "request": "launch",
            "sources": [launch.program],
            "args": launch.args,
            "env": launch
                .envs
                .into_iter()
                .map(|(k, v)| (k, serde_json::Value::String(v)))
                .collect::<serde_json::Map<_, _>>(),
        });
        if let Some(cwd) = launch.cwd {
            configuration["cwd"] = cwd.into();
        }
        if let Some(stop) = config.stop_on_entry {
            configuration["stopOnEntry"] = stop.into();
        }
        Ok(DebugScenario {
            label: config.label,
            adapter: config.adapter,
            build: None,
            config: configuration.to_string(),
            tcp_connection: None,
        })
    }
}

zed::register_extension!(ScalinoLspExtension);
