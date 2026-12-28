use super::*;

fn should_block(engine: &Engine, url: &str, source: &str, kind: &str) -> bool {
    super::should_block(engine, url, source, kind, "GET")
}

#[test]
fn exceptions_and_resource_types_preserve_cdn_content() {
    let engine = engine(&[
        "||cdn.example/ads/$image\n@@||cdn.example/ads/chapter$image\n||cdn.example/tracker$script,third-party",
    ]);
    let document = "https://novels.example/chapter";
    assert!(should_block(
        &engine,
        "https://cdn.example/ads/banner.png",
        document,
        "image"
    ));
    assert!(!should_block(
        &engine,
        "https://cdn.example/ads/chapter.png",
        document,
        "image"
    ));
    assert!(!should_block(
        &engine,
        "https://cdn.example/chapters/1.png",
        document,
        "image"
    ));
    assert!(should_block(
        &engine,
        "https://cdn.example/tracker",
        document,
        "script"
    ));
    assert!(!should_block(
        &engine,
        "https://cdn.example/tracker",
        document,
        "image"
    ));
    assert!(!should_block(
        &engine,
        "https://cdn.example/tracker",
        "https://cdn.example/",
        "script"
    ));
}

#[test]
fn compiled_list_snapshots_block_known_ads_without_blocking_chapters() {
    let engine = engine(&[
        include_str!("../../../src/main/assets/browser-adblock/easylist.txt"),
        include_str!("../../../src/main/assets/browser-adblock/abpvn.txt"),
    ]);
    assert!(should_block(
        &engine,
        "https://googleads.g.doubleclick.net/pagead/ads",
        "https://novels.example/",
        "script"
    ));
    assert!(should_block(
        &engine,
        "https://example.vn/quangcao/banner.png",
        "https://novels.example/",
        "image"
    ));
    assert!(!should_block(
        &engine,
        "https://cdn.example/chapters/1.png",
        "https://novels.example/",
        "image"
    ));
}

#[test]
fn engine_can_be_shared_across_request_threads() {
    fn assert_send_sync<T: Send + Sync>() {}
    assert_send_sync::<Mutex<Engine>>();
    let engine = std::sync::Arc::new(Mutex::new(engine(&["||ads.example^"])));
    let threads: Vec<_> = (0..8)
        .map(|_| {
            let engine = engine.clone();
            std::thread::spawn(move || {
                for _ in 0..100 {
                    assert!(should_block(
                        &engine.lock().unwrap(),
                        "https://ads.example/a",
                        "https://novels.example/",
                        "script"
                    ));
                }
            })
        })
        .collect();
    for thread in threads {
        thread.join().unwrap();
    }
}
