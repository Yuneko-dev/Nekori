use adblock::{
    Engine,
    lists::{FilterSet, ParseOptions, RuleTypes},
    request::Request,
};
use jni::{
    JNIEnv,
    objects::{JClass, JString},
    sys::jboolean,
};
use std::{
    panic::{AssertUnwindSafe, catch_unwind},
    sync::{Mutex, OnceLock},
};

// No single-thread feature: Engine must be Send. A single lock also bounds concurrent
// regex work from Chromium's request threads. The engine lives for the app process.
static ENGINE: OnceLock<Mutex<Engine>> = OnceLock::new();

fn engine(lists: &[&str]) -> Engine {
    let mut filters = FilterSet::new(false);
    for list in lists {
        filters.add_filter_list(
            list.to_string(),
            ParseOptions {
                rule_types: RuleTypes::NetworkOnly,
                ..ParseOptions::default()
            },
        );
    }
    Engine::new_with_filter_set(filters)
}

fn should_block(engine: &Engine, url: &str, source: &str, kind: &str, method: &str) -> bool {
    Request::new(url, source, kind, method)
        .map(|request| engine.check_network_request(&request).should_block())
        .unwrap_or(false)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_eu_kanade_presentation_webview_BrowserAdBlock_nativePrepare(
    mut env: JNIEnv,
    _: JClass,
    easylist: JString,
    abpvn: JString,
) -> jboolean {
    catch_unwind(AssertUnwindSafe(|| {
        if ENGINE.get().is_some() {
            return true;
        }
        let easylist: String = match env.get_string(&easylist) {
            Ok(s) => s.into(),
            Err(_) => return false,
        };
        let abpvn: String = match env.get_string(&abpvn) {
            Ok(s) => s.into(),
            Err(_) => return false,
        };
        let _ = ENGINE.set(Mutex::new(engine(&[&easylist, &abpvn])));
        true
    }))
    .unwrap_or(false) as jboolean
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_eu_kanade_presentation_webview_BrowserAdBlock_nativeShouldBlock(
    mut env: JNIEnv,
    _: JClass,
    url: JString,
    source: JString,
    kind: JString,
    method: JString,
) -> jboolean {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(engine) = ENGINE.get() else {
            return false;
        };
        let url: String = match env.get_string(&url) {
            Ok(s) => s.into(),
            Err(_) => return false,
        };
        let source: String = match env.get_string(&source) {
            Ok(s) => s.into(),
            Err(_) => return false,
        };
        let kind: String = match env.get_string(&kind) {
            Ok(s) => s.into(),
            Err(_) => return false,
        };
        let method: String = match env.get_string(&method) {
            Ok(s) => s.into(),
            Err(_) => return false,
        };
        engine
            .lock()
            .map(|engine| should_block(&engine, &url, &source, &kind, &method))
            .unwrap_or(false)
    }))
    .unwrap_or(false) as jboolean
}

#[cfg(test)]
mod tests;
