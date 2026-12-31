use jni::JNIEnv;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jstring};
use nsh_bundler::{AppInfo, BundleOptions};
use nsh_core::element::description::SetDescription;
use serde::{Deserialize, Serialize};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::PathBuf;
use std::sync::OnceLock;

const NSH_VERSION: &str = "0.10.1";

#[derive(Debug, Deserialize, Default)]
struct AppInfoInput {
    id: Option<String>,
    name: Option<String>,
    version: Option<String>,
    build: Option<u64>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct BundleSuccess {
    ok: bool,
    code: String,
    source_map: Option<String>,
    assets: Vec<String>,
    asset_root: String,
    natives: Vec<String>,
    elapsed_ms: f64,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct CompileModuleSuccess {
    ok: bool,
    code: String,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct ErrorEnvelope {
    ok: bool,
    code: String,
    message: String,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct CapabilitiesPayload {
    ok: bool,
    nsh_version: String,
    bundler_feature: String,
    split: bool,
    ui_sets: Vec<String>,
    optional_modules: Vec<String>,
    sdk_declaration_files: Vec<String>,
}

fn default_ui_sets() -> &'static [SetDescription] {
    static SETS: OnceLock<Vec<SetDescription>> = OnceLock::new();
    SETS.get_or_init(|| {
        nsh_base::registry()
            .sets()
            .into_iter()
            .map(SetDescription::from)
            .collect()
    })
}

fn err_json(code: &str, message: impl Into<String>) -> String {
    serde_json::to_string(&ErrorEnvelope {
        ok: false,
        code: code.to_string(),
        message: message.into(),
    })
    .unwrap_or_else(|_| r#"{"ok":false,"code":"INTERNAL_ERROR","message":"serialization failed"}"#.to_string())
}

fn to_jstring(env: &mut JNIEnv, value: &str) -> jstring {
    env.new_string(value)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn read_jstring(env: &mut JNIEnv, input: &JString) -> Result<String, String> {
    if input.is_null() {
        return Ok(String::new());
    }
    env.get_string(input)
        .map(|s| s.into())
        .map_err(|e| format!("JNI string read failed: {e}"))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_agentos_nshgenui_NshNativeCompiler_nativeBundleProject(
    mut env: JNIEnv,
    _class: JClass,
    project_dir: JString,
    entry_rel_path: JString,
    app_info_json: JString,
    minify: jboolean,
) -> jstring {
    let dir_str = match read_jstring(&mut env, &project_dir) {
        Ok(v) => v,
        Err(e) => return to_jstring(&mut env, &err_json("INVALID_ARGUMENT", e)),
    };
    let entry_str = match read_jstring(&mut env, &entry_rel_path) {
        Ok(v) => v,
        Err(e) => return to_jstring(&mut env, &err_json("INVALID_ARGUMENT", e)),
    };
    let app_str = match read_jstring(&mut env, &app_info_json) {
        Ok(v) => v,
        Err(e) => return to_jstring(&mut env, &err_json("INVALID_ARGUMENT", e)),
    };

    let result = catch_unwind(AssertUnwindSafe(move || {
        let project_root = PathBuf::from(&dir_str);
        let entry = project_root.join(if entry_str.is_empty() { "App.tsx" } else { &entry_str });
        let parsed_app: AppInfoInput = if app_str.trim().is_empty() {
            AppInfoInput::default()
        } else {
            serde_json::from_str(&app_str).unwrap_or_default()
        };
        let mut app = AppInfo::default();
        app.id = parsed_app.id;
        app.name = parsed_app.name;
        app.version = parsed_app.version;
        app.build = parsed_app.build;

        let options = BundleOptions {
            entry,
            minify: minify != 0,
            development: false,
            app,
            split: false,
            ui_sets: default_ui_sets().to_vec(),
            asset_root_from: None,
            validate_output: true,
            extension: None,
        };

        match nsh_bundler::bundle(&options) {
            Ok(bundle) => {
                let assets = bundle
                    .assets
                    .iter()
                    .map(|p| p.to_string_lossy().replace('\\', "/"))
                    .collect();
                let payload = BundleSuccess {
                    ok: true,
                    code: bundle.code,
                    source_map: bundle.source_map,
                    assets,
                    asset_root: bundle.asset_root.to_string_lossy().into_owned(),
                    natives: bundle.natives,
                    elapsed_ms: bundle.elapsed_ms,
                };
                serde_json::to_string(&payload)
                    .unwrap_or_else(|e| err_json("INTERNAL_ERROR", format!("encode bundle: {e}")))
            }
            Err(err) => err_json("COMPILE_FAILED", err.plain),
        }
    }));

    let json = match result {
        Ok(s) => s,
        Err(_) => err_json("COMPILER_PANIC", "NSH bundler panicked during compilation"),
    };
    to_jstring(&mut env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_agentos_nshgenui_NshNativeCompiler_nativeCompileModule(
    mut env: JNIEnv,
    _class: JClass,
    name: JString,
    source: JString,
) -> jstring {
    let name_str = match read_jstring(&mut env, &name) {
        Ok(v) => v,
        Err(e) => return to_jstring(&mut env, &err_json("INVALID_ARGUMENT", e)),
    };
    let source_str = match read_jstring(&mut env, &source) {
        Ok(v) => v,
        Err(e) => return to_jstring(&mut env, &err_json("INVALID_ARGUMENT", e)),
    };

    let result = catch_unwind(AssertUnwindSafe(move || {
        match nsh_bundler::compile_module(&name_str, &source_str, default_ui_sets()) {
            Ok(code) => serde_json::to_string(&CompileModuleSuccess { ok: true, code })
                .unwrap_or_else(|e| err_json("INTERNAL_ERROR", format!("encode module: {e}"))),
            Err(err) => err_json("COMPILE_FAILED", err),
        }
    }));

    let json = match result {
        Ok(s) => s,
        Err(_) => err_json("COMPILER_PANIC", "NSH single-module compiler panicked"),
    };
    to_jstring(&mut env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_agentos_nshgenui_NshNativeCompiler_nativeDescribeCapabilities(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let result = catch_unwind(AssertUnwindSafe(|| {
        let ui_sets: Vec<String> = default_ui_sets()
            .iter()
            .map(|s| s.specifier.clone())
            .collect();
        let sdk_declaration_files: Vec<String> = nsh_bundler::type_definitions()
            .into_iter()
            .map(|(path, _)| path)
            .collect();
        let payload = CapabilitiesPayload {
            ok: true,
            nsh_version: NSH_VERSION.to_string(),
            bundler_feature: "bundle".to_string(),
            split: false,
            ui_sets,
            optional_modules: vec![
                "plot".to_string(),
                "editor".to_string(),
                "rich-editor".to_string(),
                "emoji-picker".to_string(),
                "highlight".to_string(),
                "term".to_string(),
                "svg".to_string(),
            ],
            sdk_declaration_files,
        };
        serde_json::to_string(&payload)
            .unwrap_or_else(|e| err_json("INTERNAL_ERROR", format!("encode capabilities: {e}")))
    }));

    let json = match result {
        Ok(s) => s,
        Err(_) => err_json("COMPILER_PANIC", "NSH capability query panicked"),
    };
    to_jstring(&mut env, &json)
}
