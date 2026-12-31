// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

use serde::Deserialize;
use serde_json::{json, Value};
use zed_extension_api::{
    self as zed, settings::LspSettings, Extension, LanguageServerId, Worktree,
};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Settings {
    launch: Launch,
    #[serde(default = "empty_object")]
    server: Value,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Launch {
    jar_path: String,
    java_path: Option<String>,
    jvm_args: Option<Vec<String>>,
}
fn empty_object() -> Value {
    json!({})
}
fn parse_settings(value: Value) -> Result<Settings, String> {
    let settings: Settings =
        serde_json::from_value(value).map_err(|e| format!("Invalid lsp.gvy.settings: {e}"))?;
    let server = settings
        .server
        .as_object()
        .ok_or("lsp.gvy.settings.server must be an object")?;
    if server
        .keys()
        .any(|key| !key.starts_with("groovy.") && !key.starts_with("jenkins."))
    {
        return Err("lsp.gvy.settings.server keys must start with groovy. or jenkins.".into());
    }
    validate_path(
        "lsp.gvy.settings.launch.jar_path",
        &settings.launch.jar_path,
    )?;
    if let Some(path) = &settings.launch.java_path {
        validate_path("lsp.gvy.settings.launch.java_path", path)?;
    }
    if settings
        .launch
        .jvm_args
        .as_ref()
        .is_some_and(|args| args.iter().any(|arg| arg.contains('\0')))
    {
        return Err("lsp.gvy.settings.launch.jvm_args cannot contain NUL".into());
    }
    Ok(settings)
}
fn validate_path(name: &str, path: &str) -> Result<(), String> {
    // The initial experiment targets macOS; WASM cannot inspect arbitrary host paths.
    if !path.starts_with('/') || path.contains('\0') {
        return Err(format!("{name} must be an absolute host path without NUL"));
    }
    Ok(())
}
/// Keeps JVM output off stdout, which carries the LSP stream. `-Xlog:disable` must come first; it is applied even
/// when the user supplies `jvm_args`, which follow so a later `-Xlog:...:stderr` option still wins.
const STDOUT_SAFE_JVM_ARGS: [&str; 3] = [
    "-Xlog:disable",
    "-Xlog:all=warning:stderr",
    "-XX:+DisplayVMOutputToStderr",
];
fn launch_command(
    launch: &Launch,
    java_home: Option<&str>,
    which: impl Fn(&str) -> Option<String>,
) -> Result<(String, Vec<String>), String> {
    let (candidate, source) = if let Some(path) = &launch.java_path {
        (path.clone(), "lsp.gvy.settings.launch.java_path")
    } else if let Some(home) = java_home.filter(|home| !home.is_empty()) {
        validate_path("JAVA_HOME", home)?;
        (
            format!("{}/bin/java", home.trim_end_matches('/')),
            "JAVA_HOME/bin/java",
        )
    } else {
        ("java".to_owned(), "java on the worktree PATH")
    };
    let java = which(&candidate).ok_or_else(|| {
        format!(
            "Cannot find an executable at {source}; configure Java 17 or newer for this worktree"
        )
    })?;
    let mut args: Vec<String> = STDOUT_SAFE_JVM_ARGS
        .iter()
        .map(|arg| (*arg).to_owned())
        .collect();
    args.extend(
        launch
            .jvm_args
            .clone()
            .unwrap_or_else(|| vec!["-Xmx2g".into()]),
    );
    args.extend(["-jar".into(), launch.jar_path.clone()]);
    Ok((java, args))
}
struct Gvy;
fn settings(_id: &LanguageServerId, worktree: &Worktree) -> Result<Settings, String> {
    let settings = LspSettings::for_worktree("gvy", worktree)?;
    parse_lsp_settings(settings.settings, settings.initialization_options)
}

fn parse_lsp_settings(
    settings: Option<Value>,
    initialization_options: Option<Value>,
) -> Result<Settings, String> {
    if initialization_options.is_some_and(|value| !value.is_null()) {
        return Err("lsp.gvy.initialization_options is unsupported; use lsp.gvy.settings.server for startup and live server configuration".into());
    }
    parse_settings(
        settings.ok_or("Set lsp.gvy.settings.launch.jar_path to an absolute local JAR path")?,
    )
}
impl Extension for Gvy {
    fn new() -> Self {
        Self
    }
    fn language_server_command(
        &mut self,
        id: &LanguageServerId,
        worktree: &Worktree,
    ) -> zed::Result<zed::Command> {
        let settings = settings(id, worktree)?;
        let env = worktree.shell_env();
        let java_home = env
            .iter()
            .find(|(key, _)| key == "JAVA_HOME")
            .map(|(_, value)| value.as_str());
        let (command, args) = launch_command(&settings.launch, java_home, |candidate| {
            worktree.which(candidate)
        })?;
        Ok(zed::Command {
            command,
            args,
            env: vec![],
        })
    }
    fn language_server_initialization_options(
        &mut self,
        id: &LanguageServerId,
        worktree: &Worktree,
    ) -> zed::Result<Option<Value>> {
        Ok(Some(settings(id, worktree)?.server))
    }
    fn language_server_workspace_configuration(
        &mut self,
        id: &LanguageServerId,
        worktree: &Worktree,
    ) -> zed::Result<Option<Value>> {
        Ok(Some(settings(id, worktree)?.server))
    }
}
zed::register_extension!(Gvy);
#[cfg(test)]
mod tests;
