//! Request validation, note rendering and the endpoint end to end (fake summary model).

use super::render::{Body, ClipNote, clean_page_text, html_to_text, render, split_text};
use super::*;
use ln_platform::{MemoryStore, SecretStore};
use ln_types::{AppPaths, Provider, ProviderKind, UiLanguage};
use serde_json::json;
use std::io::{Read, Write};
use wiremock::matchers::{method, path};
use wiremock::{Mock, MockServer, ResponseTemplate};

fn page(text: &str) -> ClipRequest {
    ClipRequest {
        kind: ClipKind::Page,
        url: "https://example.com/a/b(c)".into(),
        title: Some("  Ein   Artikel ".into()),
        site_name: Some("Example".into()),
        byline: Some("Erika Muster".into()),
        lang: Some("de-DE".into()),
        text: Some(text.into()),
        html: None,
        selection: None,
        youtube: None,
    }
}

#[test]
fn validation() {
    let mut r = page("Absatz eins.\n\nAbsatz zwei.");
    r.validate().unwrap();
    assert_eq!(r.title.as_deref(), Some("Ein Artikel"));
    assert_eq!(r.lang.as_deref(), Some("de"));

    for bad in ["ftp://x", "javascript:alert(1)", "https://exa mple.com", ""] {
        let mut r = page("x");
        r.url = bad.into();
        assert!(r.validate().is_err(), "{bad}");
    }
    let mut empty = page("   ");
    assert!(empty.validate().is_err());
    let mut sel = page("");
    sel.selection = Some("Nur das".into());
    assert!(sel.validate().is_ok());
    let mut odd_lang = page("x");
    odd_lang.lang = Some("not a language".into());
    odd_lang.validate().unwrap();
    assert_eq!(odd_lang.lang, None);

    // YouTube: the id comes from the URL when missing; empty cues are dropped and sorted.
    let mut yt: ClipRequest = serde_json::from_value(json!({
        "kind": "youtube", "url": "https://youtu.be/dQw4w9WgXcQ", "title": "Song",
        "youtube": {"transcript": [{"start_ms": 5000, "text": "b"}, {"start_ms": 1000, "dur_ms": 900, "text": "a"}, {"start_ms": 2000, "text": "  "}]}
    }))
    .unwrap();
    yt.validate().unwrap();
    let y = yt.youtube.as_ref().unwrap();
    assert_eq!(y.video_id, "dQw4w9WgXcQ");
    assert_eq!(y.transcript.as_ref().unwrap().iter().map(|c| c.text.as_str()).collect::<Vec<_>>(), vec!["a", "b"]);
    let mut no_id: ClipRequest = serde_json::from_value(json!({"kind": "youtube", "url": "https://example.com/v"})).unwrap();
    assert!(no_id.validate().is_err());
    let mut bad_id: ClipRequest =
        serde_json::from_value(json!({"kind": "youtube", "url": "https://youtu.be/x", "youtube": {"video_id": "../../etc"}})).unwrap();
    assert!(bad_id.validate().is_err());
    assert!(serde_json::from_value::<ClipRequest>(json!({"kind": "pdf", "url": "https://x"})).is_err());
}

fn created() -> chrono::DateTime<chrono::FixedOffset> {
    chrono::DateTime::parse_from_rfc3339("2026-11-26T10:15:00+01:00").unwrap()
}

#[test]
fn renders_page_note() {
    let n = ClipNote {
        kind: ClipKind::Page,
        url: "https://example.com/a(b)".into(),
        title: "Ein Artikel".into(),
        site_name: Some("Example".into()),
        byline: Some("Erika".into()),
        channel: None,
        duration_ms: None,
        lang: Some("de".into()),
        created: created(),
        summary: Ok(WebSummary {
            title: "x".into(),
            summary: "Es geht um A. Und um B.".into(),
            key_points: vec!["- A ist wichtig".into(), "B auch".into()],
            language: Some("de".into()),
        }),
        body: Body::Page { text: "Absatz eins.\n\n<!-- ln:transcript -->\nAbsatz zwei.".into(), selection: false },
    };
    let text = render(&n, UiLanguage::De);
    let note = ln_notes::Note::parse(&text).unwrap();
    let f = note.front.as_ref().unwrap();
    assert_eq!(f.source.as_deref(), Some("https://example.com/a(b)"));
    assert_eq!(f.source_kind.as_deref(), Some("page"));
    assert_eq!(f.title.as_deref(), Some("Ein Artikel"));
    assert_eq!(f.languages, vec![Lang::new("de")]);
    assert!(f.channel.is_none() && f.duration.is_none());
    assert!(text.contains("# Ein Artikel\n\n[example.com](https://example.com/a%28b%29) · Example · Erika\n"), "{text}");
    assert!(text.contains("## Zusammenfassung\nEs geht um A. Und um B.\n\n### Kernpunkte\n- A ist wichtig\n- B auch\n"), "{text}");
    assert!(text.contains("## Seitentext\nAbsatz eins."));
    // Outside text can't open sections.
    assert!(note.section(&ln_notes::SectionKind::Transcript).is_none(), "{text}");
    assert_eq!(note.render(), text, "parse and render roundtrip");

    let failed = ClipNote { summary: Err("Der OpenRouter-API-Schlüssel fehlt.".into()), ..n };
    let text = render(&failed, UiLanguage::En);
    assert!(text.contains("## Summary\n> **No summary:** Der OpenRouter-API-Schlüssel fehlt.\n"), "{text}");
    assert!(text.contains("## Page text\n"));
}

#[test]
fn renders_youtube_note_with_linked_transcript() {
    let cue = |s: u64, t: &str| CaptionCue { start_ms: s, dur_ms: 2000, text: t.into() };
    let n = ClipNote {
        kind: ClipKind::Youtube,
        url: "https://www.youtube.com/watch?v=jNQXAC9IVRw".into(),
        title: "Me at the zoo".into(),
        site_name: None,
        byline: None,
        channel: Some("jawed (official)".into()),
        duration_ms: Some(19_000),
        lang: Some("en".into()),
        created: created(),
        summary: Ok(WebSummary { title: "t".into(), summary: "Elephants.".into(), key_points: vec![], language: None }),
        body: Body::Video {
            video_id: "jNQXAC9IVRw".into(),
            lines: vec![cue(1200, "All right, so here we are"), cue(62_000, "long trunks")],
            transcriber: Some("youtube/captions".into()),
        },
    };
    let text = render(&n, UiLanguage::De);
    let note = ln_notes::Note::parse(&text).unwrap();
    let f = note.front.as_ref().unwrap();
    assert_eq!(f.source_kind.as_deref(), Some("youtube"));
    assert_eq!(f.channel.as_deref(), Some("jawed (official)"));
    assert_eq!(f.duration.as_deref(), Some("00:00:19"));
    assert_eq!(f.transcription.as_deref(), Some("youtube/captions"));
    assert!(text.contains("[YouTube](https://www.youtube.com/watch?v=jNQXAC9IVRw) · jawed (official) · 0:19\n"), "{text}");
    assert!(!text.contains("Kernpunkte"));
    assert!(
        text.contains(
            "## Transkript\n[00:00:01](https://www.youtube.com/watch?v=jNQXAC9IVRw&t=1s) jawed official (en): All right, so here we are\n"
        ),
        "{text}"
    );
    let lines = note.transcript_lines();
    assert_eq!(lines.len(), 2);
    assert_eq!(lines[1].at_ms, 62_000);
    assert_eq!(lines[1].link.as_deref(), Some("https://www.youtube.com/watch?v=jNQXAC9IVRw&t=62s"));
    assert_eq!(lines[1].label, "jawed official");
    // The summary stays before the transcript.
    assert!(text.find("<!-- ln:summary -->").unwrap() < text.find("<!-- ln:transcript -->").unwrap());
}

#[test]
fn text_helpers() {
    assert_eq!(clean_page_text("  a \n b\n\n\n\n c  "), "a\nb\n\nc");
    assert_eq!(
        html_to_text("<article><h1>T</h1><p>Eins &amp; <b>zwei</b></p><script>x()</script><ul><li>drei</li></ul></article>"),
        "T\n\nEins & zwei\n\ndrei"
    );
    let parts = split_text("aaaa\nbbbb\ncccc\n", 10);
    assert_eq!(parts, vec!["aaaa\nbbbb\n", "cccc\n"]);
    assert_eq!(split_text(&"x".repeat(25), 10).len(), 3);
}

#[test]
fn token_is_created_once_and_survives_a_restart() {
    let dir = tempfile::tempdir().unwrap();
    let secrets = Arc::new(MemoryStore::default());
    let (core, _rx) = Core::start(AppPaths::in_dir(dir.path()), secrets.clone()).unwrap();
    let t = core.clip_token();
    assert_eq!(t.len(), 64);
    assert!(t.bytes().all(|b| b.is_ascii_hexdigit()));
    assert_eq!(core.clip_token(), t);
    assert!(core.clip_token_stored());
    assert_eq!(secrets.get(TOKEN_KEY).as_deref(), Some(t.as_str()));
    let t2 = core.regenerate_clip_token();
    assert_ne!(t, t2);
    assert_eq!(core.clip_token(), t2);
    core.shutdown();
}

/// A secret store that can't store anything (no Secret Service running).
struct BrokenStore;
impl SecretStore for BrokenStore {
    fn get(&self, _: &str) -> Option<String> {
        None
    }
    fn set(&self, _: &str, _: &str) -> ln_platform::Result<()> {
        Err(ln_platform::Error::Other("no secret service".into()))
    }
    fn delete(&self, _: &str) -> ln_platform::Result<()> {
        Ok(())
    }
}

#[test]
fn token_without_secret_store_lives_in_a_private_file() {
    let dir = tempfile::tempdir().unwrap();
    let paths = AppPaths::in_dir(dir.path());
    let (core, _rx) = Core::start(paths.clone(), Arc::new(BrokenStore)).unwrap();
    let t = core.clip_token();
    assert_eq!(t.len(), 64);
    assert!(core.clip_token_stored());
    assert_eq!(core.clip_token(), t);
    let file = paths.data_dir.join(TOKEN_KEY);
    #[cfg(unix)]
    assert_eq!(std::os::unix::fs::PermissionsExt::mode(&std::fs::metadata(&file).unwrap().permissions()) & 0o777, 0o600);
    core.shutdown();
    drop(core);
    // A headless computer keeps its token across restarts, so the paired phone keeps working.
    let (core, _rx) = Core::start(paths, Arc::new(BrokenStore)).unwrap();
    assert_eq!(core.clip_token(), t);
    let t2 = core.regenerate_clip_token();
    assert_eq!(std::fs::read_to_string(&file).unwrap(), t2);
    core.shutdown();
}

// ---- endpoint end to end ------------------------------------------------------------------

/// A minimal HTTP/1.1 client (the app's own crates may not use reqwest outside `ln-ai`).
fn http(port: u16, method: &str, path: &str, headers: &[(&str, &str)], body: &str) -> (u16, serde_json::Value) {
    let mut s = std::net::TcpStream::connect(("127.0.0.1", port)).unwrap();
    let mut req = format!("{method} {path} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\nContent-Length: {}\r\n", body.len());
    for (k, v) in headers {
        req.push_str(&format!("{k}: {v}\r\n"));
    }
    req.push_str("\r\n");
    req.push_str(body);
    s.write_all(req.as_bytes()).unwrap();
    let mut out = String::new();
    s.read_to_string(&mut out).unwrap();
    let status = out.split_whitespace().nth(1).unwrap().parse().unwrap();
    let body = out.split_once("\r\n\r\n").map(|x| x.1).unwrap_or("");
    (status, serde_json::from_str(body).unwrap_or(serde_json::Value::Null))
}

fn wait_done(port: u16, auth: &str, job: &str) -> serde_json::Value {
    for _ in 0..200 {
        let (code, v) = http(port, "GET", &format!("/v1/clip/{job}"), &[("Authorization", auth)], "");
        assert_eq!(code, 200, "{v}");
        if v["status"] != "pending" {
            return v;
        }
        std::thread::sleep(std::time::Duration::from_millis(50));
    }
    panic!("job {job} did not finish");
}

#[test]
fn endpoint_saves_page_and_video_notes() {
    let rt = tokio::runtime::Runtime::new().unwrap();
    let server = rt.block_on(async {
        let s = MockServer::start().await;
        let summary =
            json!({"title": "Modelltitel", "summary": "Der Artikel erklärt A. Danach B.", "key_points": ["A", "B"], "language": "de"});
        Mock::given(method("POST"))
            .and(path("/chat/completions"))
            .respond_with(
                ResponseTemplate::new(200).set_body_json(json!({"model": "m", "choices": [{"message": {"content": summary.to_string()}}],
                "usage": {"prompt_tokens": 100, "completion_tokens": 50}})),
            )
            .mount(&s)
            .await;
        s
    });
    let dir = tempfile::tempdir().unwrap();
    let secrets = Arc::new(MemoryStore::default());
    secrets.set("openrouter", "test-key").unwrap();
    let (core, _rx) = Core::start(AppPaths::in_dir(dir.path()), secrets).unwrap();
    let uri = server.uri();
    core.update_settings(|s| {
        s.first_run_done = true;
        s.providers.push(Provider {
            id: "mock".into(),
            name: "Mock".into(),
            kind: ProviderKind::Custom,
            base_url: uri.clone(),
            headers: vec![],
            is_cloud: true,
        });
        s.roles.summary = Some(ln_types::RoleConfig { provider: "mock".into(), model: "m".into() });
        s.roles.embeddings.provider = "none".into();
        s.general.ui_language = Some(UiLanguage::De);
        s.clip.port = 0;
    });
    assert_eq!(core.clip_server_status(), ClipServerStatus::Off, "the app starts the endpoint, not Core::start");
    core.start_clip_server();
    let ClipServerStatus::Running { port } = core.clip_server_status() else { panic!("{:?}", core.clip_server_status()) };
    let token = core.clip_token();
    let auth = format!("Bearer {token}");
    let ext = ("Origin", "moz-extension://4f1c-test");

    // Guards.
    assert_eq!(http(port, "GET", "/v1/ping", &[], "").0, 401);
    assert_eq!(http(port, "GET", "/v1/ping", &[("Authorization", "Bearer nope")], "").0, 401);
    assert_eq!(http(port, "GET", "/v1/ping", &[("Authorization", &auth), ("Origin", "https://evil.example")], "").0, 403);
    assert_eq!(http(port, "OPTIONS", "/v1/clip", &[ext], "").0, 204);
    let (code, v) = http(port, "GET", "/v1/ping", &[("Authorization", &auth), ext], "");
    assert_eq!((code, v["app"].as_str(), v["api"].as_u64()), (200, Some("live-notes"), Some(2)));
    assert_eq!(http(port, "POST", "/v1/clip", &[("Authorization", &auth)], "{not json").0, 400);
    assert_eq!(http(port, "POST", "/v1/clip", &[("Authorization", &auth)], r#"{"kind":"page","url":"https://x.example"}"#).0, 400);
    assert_eq!(http(port, "GET", "/v1/clip/unknown", &[("Authorization", &auth)], "").0, 404);
    // An announced body over the limit is refused before it is read.
    let mut s = std::net::TcpStream::connect(("127.0.0.1", port)).unwrap();
    let head = format!(
        "POST /v1/clip HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\nAuthorization: {auth}\r\nContent-Length: {}\r\n\r\n",
        super::server::BODY_LIMIT + 1
    );
    s.write_all(head.as_bytes()).unwrap();
    let mut out = String::new();
    let _ = s.read_to_string(&mut out);
    assert!(out.starts_with("HTTP/1.1 413"), "{out}");

    // A page.
    let body = json!({"kind": "page", "url": "https://example.com/artikel", "title": "Ein Artikel", "site_name": "Example",
        "lang": "de", "text": "Erster Absatz.\n\nZweiter Absatz."});
    let (code, v) =
        http(port, "POST", "/v1/clip", &[("Authorization", &auth), ("Content-Type", "application/json"), ext], &body.to_string());
    assert_eq!(code, 202, "{v}");
    let job = wait_done(port, &auth, v["job_id"].as_str().unwrap());
    assert_eq!(job["status"], "done", "{job}");
    assert_eq!(job["title"], "Ein Artikel");
    let page_path = PathBuf::from(job["path"].as_str().unwrap());
    // Clips live where recordings do, so the note list shows them under today.
    let month = chrono::Local::now().format("%Y/%m").to_string();
    assert!(page_path.starts_with(core.notes_dir().join(&month)), "{}", page_path.display());
    assert!(page_path.file_name().unwrap().to_string_lossy().ends_with(" Ein Artikel.md"));
    let text = std::fs::read_to_string(&page_path).unwrap();
    assert!(text.contains("source_kind: page"), "{text}");
    assert!(text.contains("labels:\n- Web\n- example.com\n"), "{text}");
    let entry = core.list_notes().into_iter().find(|n| n.path == page_path).unwrap();
    assert!(!entry.is_recording);
    assert!(text.contains("Der Artikel erklärt A. Danach B.\n\n### Kernpunkte\n- A\n- B\n"), "{text}");
    assert!(text.contains("## Seitentext\nErster Absatz.\n\nZweiter Absatz.\n"), "{text}");

    // The same page again gets its own file.
    let (_, v) = http(port, "POST", "/v1/clip", &[("Authorization", &auth)], &body.to_string());
    let again = wait_done(port, &auth, v["job_id"].as_str().unwrap());
    assert_ne!(again["path"], job["path"]);
    assert!(again["path"].as_str().unwrap().ends_with(" Ein Artikel 2.md"));

    // A video with the transcript from the extension.
    let video = json!({"kind": "youtube", "url": "https://www.youtube.com/watch?v=jNQXAC9IVRw", "title": "Me at the zoo",
        "youtube": {"video_id": "jNQXAC9IVRw", "channel": "jawed", "duration_s": 19, "transcript_lang": "en", "transcript_source": "innertube",
            "transcript": [{"start_ms": 1200, "dur_ms": 2160, "text": "All right, so here we are, in front of the elephants"},
                           {"start_ms": 5318, "dur_ms": 2656, "text": "the cool thing about these guys is that they have really..."}]}});
    let (code, v) = http(port, "POST", "/v1/clip", &[("Authorization", &auth), ext], &video.to_string());
    assert_eq!(code, 202, "{v}");
    let job = wait_done(port, &auth, v["job_id"].as_str().unwrap());
    assert_eq!(job["status"], "done", "{job}");
    let p = PathBuf::from(job["path"].as_str().unwrap());
    assert!(p.starts_with(core.notes_dir().join(&month)), "{}", p.display());
    assert!(!core.list_notes().into_iter().find(|n| n.path == p).unwrap().is_recording, "clipped videos are not recordings");
    let text = std::fs::read_to_string(&p).unwrap();
    let note = ln_notes::Note::parse(&text).unwrap();
    assert_eq!(note.front.as_ref().unwrap().channel.as_deref(), Some("jawed"));
    assert_eq!(note.front.as_ref().unwrap().duration.as_deref(), Some("00:00:19"));
    let lines = note.transcript_lines();
    assert_eq!(lines.len(), 1, "short cues are merged: {text}");
    assert_eq!(lines[0].link.as_deref(), Some("https://www.youtube.com/watch?v=jNQXAC9IVRw&t=1s"));
    assert!(lines[0].text.ends_with("they have really..."));
    // The new notes are listed (and indexed by the regular watcher).
    let listed: Vec<_> = core.list_notes().into_iter().map(|n| n.path).collect();
    assert!(listed.contains(&p) && listed.contains(&page_path));

    // Turning the endpoint off closes the port.
    core.update_settings(|s| s.clip.enabled = false);
    assert_eq!(core.clip_server_status(), ClipServerStatus::Off);
    std::thread::sleep(std::time::Duration::from_millis(100));
    assert!(std::net::TcpStream::connect(("127.0.0.1", port)).is_err());
    core.shutdown();
}

#[test]
fn page_is_saved_without_a_summary_model() {
    let dir = tempfile::tempdir().unwrap();
    let (core, _rx) = Core::start(AppPaths::in_dir(dir.path()), Arc::new(MemoryStore::default())).unwrap();
    core.update_settings(|s| {
        s.general.ui_language = Some(UiLanguage::En);
        s.roles.embeddings.provider = "none".into();
    });
    let mut req = page("Only text.");
    req.lang = None;
    let (path, title) = core.clip_now(req, &|_, _| {}).unwrap();
    assert_eq!(title, "Ein Artikel");
    let text = std::fs::read_to_string(path).unwrap();
    assert!(text.contains("## Summary\n> **No summary:** The OpenRouter API key is missing."), "{text}");
    assert!(text.contains("## Page text\nOnly text.\n"));
    core.shutdown();
}

// ---- companion app (docs/companion-api.md) ------------------------------------------------

fn wait_item(port: u16, auth: &str, id: &str) -> serde_json::Value {
    for _ in 0..400 {
        let (code, v) = http(port, "GET", &format!("/v1/items/{id}"), &[("Authorization", auth)], "");
        assert_eq!(code, 200, "{v}");
        if v["status"] != "pending" {
            return v;
        }
        std::thread::sleep(std::time::Duration::from_millis(50));
    }
    panic!("item {id} did not finish");
}

/// 1×1 PNG.
const PNG: &[u8] = &[
    0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44, 0x52, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00,
    0x00, 0x01, 0x08, 0x06, 0x00, 0x00, 0x00, 0x1f, 0x15, 0xc4, 0x89, 0x00, 0x00, 0x00, 0x0d, 0x49, 0x44, 0x41, 0x54, 0x78, 0x9c, 0x63,
    0xf8, 0xcf, 0xc0, 0xf0, 0x1f, 0x00, 0x05, 0x00, 0x01, 0xff, 0x89, 0x99, 0x3d, 0x1d, 0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4e, 0x44,
    0xae, 0x42, 0x60, 0x82,
];

#[test]
fn companion_saves_shares_and_serves_notes_read_only() {
    let rt = tokio::runtime::Runtime::new().unwrap();
    let server = rt.block_on(async {
        let s = MockServer::start().await;
        let uri = s.uri();
        Mock::given(method("GET"))
            .and(path("/status/123"))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"code": 200, "message": "OK", "tweet": {
                "url": "https://x.com/ann/status/123", "text": "Ein Bild vom See", "lang": "de", "created_timestamp": 1764841200,
                "author": {"name": "Ann", "screen_name": "ann"},
                "media": {"all": [{"type": "photo", "url": format!("{uri}/img/see.png"), "altText": "Der See"}]},
                "quote": {"url": "https://x.com/bo/status/7", "text": "Zitierter Text", "author": {"name": "Bo", "screen_name": "bo"}}
            }})))
            .mount(&s)
            .await;
        Mock::given(method("GET"))
            .and(path("/img/see.png"))
            .respond_with(ResponseTemplate::new(200).insert_header("content-type", "image/png").set_body_bytes(PNG))
            .mount(&s)
            .await;
        s
    });
    *x::FX_API.write() = Some(server.uri());
    let dir = tempfile::tempdir().unwrap();
    let (core, _rx) = Core::start(AppPaths::in_dir(dir.path()), Arc::new(MemoryStore::default())).unwrap();
    core.update_settings(|s| {
        s.first_run_done = true;
        s.roles.embeddings.provider = "none".into();
        s.general.ui_language = Some(UiLanguage::De);
        s.clip.port = 0;
    });
    core.start_clip_server();
    let ClipServerStatus::Running { port } = core.clip_server_status() else { panic!("{:?}", core.clip_server_status()) };
    let auth = format!("Bearer {}", core.clip_token());
    let a = [("Authorization", auth.as_str()), ("Content-Type", "application/json")];
    let month = chrono::Local::now().format("%Y/%m").to_string();

    // Guards: token and ids.
    assert_eq!(http(port, "GET", "/v1/notes", &[], "").0, 401);
    assert_eq!(http(port, "POST", "/v1/share", &a, r#"{"id":"x","text":"a"}"#).0, 400);
    assert_eq!(http(port, "POST", "/v1/share", &a, r#"{"id":"aaaaaaaa-0"}"#).0, 400);
    assert_eq!(http(port, "GET", "/v1/items/aaaaaaaa-unknown", &a, "").0, 404);

    // Shared text without a link becomes a note; resending the id doesn't make a second one.
    let (code, v) = http(port, "POST", "/v1/share", &a, r#"{"id":"aaaaaaaa-1","text":"Einkaufsliste\nMilch und Brot"}"#);
    assert_eq!((code, v["status"].as_str()), (202, Some("pending")), "{v}");
    let item = wait_item(port, &auth, "aaaaaaaa-1");
    assert_eq!((item["status"].as_str(), item["title"].as_str()), (Some("done"), Some("Einkaufsliste")), "{item}");
    let rel = item["path"].as_str().unwrap().to_string();
    assert!(rel.starts_with(&month) && rel.ends_with(" Einkaufsliste.md"), "{rel}");
    let (code, again) = http(port, "POST", "/v1/share", &a, r#"{"id":"aaaaaaaa-1","text":"Einkaufsliste\nMilch und Brot"}"#);
    assert_eq!((code, again["path"].as_str()), (200, Some(rel.as_str())));
    let (code, note) = http(port, "GET", &format!("/v1/note?path={}", rel.replace(' ', "%20")), &a, "");
    assert_eq!(code, 200, "{note}");
    assert!(note["content"].as_str().unwrap().contains("Milch und Brot"));
    assert_eq!(note["title"], "Einkaufsliste");

    // A post on X with its image and the quoted post.
    let (code, v) = http(port, "POST", "/v1/share", &a, r#"{"id":"aaaaaaaa-2","text":"Schau: https://x.com/ann/status/123?s=20"}"#);
    assert_eq!(code, 202, "{v}");
    let item = wait_item(port, &auth, "aaaaaaaa-2");
    assert_eq!(item["status"], "done", "{item}");
    assert_eq!(item["title"], "Ann: Ein Bild vom See");
    let rel = item["path"].as_str().unwrap().to_string();
    let text = std::fs::read_to_string(core.notes_dir().join(&rel)).unwrap();
    assert!(text.contains("source_kind: x"), "{text}");
    assert!(text.contains("*Ann (@ann) · "), "{text}");
    assert!(text.contains("Ein Bild vom See\n"), "{text}");
    assert!(text.contains("### Zitierter Beitrag [öffnen](https://x.com/bo/status/7)"), "{text}");
    assert!(!text.contains("## Zusammenfassung"), "posts get no summary: {text}");
    let img = text.lines().find_map(ln_notes::parse_image_line).expect("image line");
    assert_eq!(img.0, "Der See");
    assert!(img.1.starts_with("assets/") && img.1.ends_with(".png"), "{img:?}");
    // The image as the phone loads it: relative to the note's folder.
    let img_rel = format!("{month}/{}", img.1);
    let mut s = std::net::TcpStream::connect(("127.0.0.1", port)).unwrap();
    write!(s, "GET /v1/file?path={img_rel} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\nAuthorization: {auth}\r\n\r\n")
        .unwrap();
    let mut raw = Vec::new();
    s.read_to_end(&mut raw).unwrap();
    let head = String::from_utf8_lossy(&raw[..raw.windows(4).position(|w| w == b"\r\n\r\n").unwrap()]).to_lowercase();
    assert!(head.starts_with("http/1.1 200") && head.contains("content-type: image/png"), "{head}");
    assert!(raw.ends_with(PNG));
    // Only images inside the notes folder.
    assert_eq!(http(port, "GET", &format!("/v1/file?path={}", rel.replace(' ', "%20")), &a, "").0, 404);
    assert_eq!(http(port, "GET", "/v1/file?path=../../etc/passwd", &a, "").0, 404);
    assert_eq!(http(port, "GET", "/v1/note?path=../settings.json", &a, "").0, 404);

    // A page that can't be loaded is still kept as a link.
    let (code, _) = http(port, "POST", "/v1/share", &a, r#"{"id":"aaaaaaaa-3","url":"http://127.0.0.1:9/nichts","title":"Später lesen"}"#);
    assert_eq!(code, 202);
    let item = wait_item(port, &auth, "aaaaaaaa-3");
    assert_eq!((item["status"].as_str(), item["title"].as_str()), (Some("done"), Some("Später lesen")), "{item}");
    let text = std::fs::read_to_string(core.notes_dir().join(item["path"].as_str().unwrap())).unwrap();
    assert!(text.contains("<http://127.0.0.1:9/nichts>") && text.contains("> Inhalt nicht geladen:"), "{text}");

    // The list: newest first, read-only; there is no way to change or delete a note.
    let (code, list) = http(port, "GET", "/v1/notes?limit=10", &a, "");
    assert_eq!(code, 200, "{list}");
    let titles: Vec<&str> = list["notes"].as_array().unwrap().iter().filter_map(|n| n["title"].as_str()).collect();
    assert!(titles.contains(&"Einkaufsliste") && titles.contains(&"Ann: Ein Bild vom See"), "{titles:?}");
    assert!(list["notes"][0]["created"].as_str().is_some());
    assert_eq!(http(port, "DELETE", "/v1/note?path=x.md", &a, "").0, 405);
    assert_eq!(http(port, "POST", "/v1/note", &a, "{}").0, 405);

    // Audio: checks first; a file that is no audio fails, and may then be sent again.
    let audio = |id: &str, ctype: &str, body: &str| {
        http(
            port,
            "POST",
            &format!("/v1/audio?id={id}&recorded_at=2026-12-04T10:12:00%2B01:00"),
            &[("Authorization", &auth), ("Content-Type", ctype)],
            body,
        )
    };
    assert_eq!(audio("bad", "audio/ogg", "x").0, 400);
    assert_eq!(audio("aaaaaaaa-4", "text/html", "x").0, 400);
    assert_eq!(audio("aaaaaaaa-4", "audio/ogg", "").0, 400);
    assert_eq!(http(port, "GET", "/v1/items/aaaaaaaa-4", &a, "").0, 404, "a refused upload leaves nothing");
    let (code, v) = audio("aaaaaaaa-5", "audio/ogg", "OggS but not really");
    assert_eq!(code, 202, "{v}");
    let item = wait_item(port, &auth, "aaaaaaaa-5");
    assert_eq!(item["status"], "error", "{item}");
    assert!(item["error"].as_str().unwrap().contains("ffmpeg") || item["error"].as_str().unwrap().contains("Tondatei"), "{item}");
    let (code, v) = audio("aaaaaaaa-5", "audio/ogg", "OggS again");
    assert_eq!((code, v["status"].as_str()), (202, Some("pending")), "a failed item starts again: {v}");
    wait_item(port, &auth, "aaaaaaaa-5");
    let uploads = core.companion_uploads_dir();
    assert!(std::fs::read_dir(&uploads).map(|d| d.count()).unwrap_or(0) == 0, "uploads are deleted");

    // Finished items survive a restart; the phone's resend is answered from them.
    core.shutdown();
    drop(core);
    let (core, _rx) = Core::start(AppPaths::in_dir(dir.path()), Arc::new(MemoryStore::default())).unwrap();
    assert_eq!(core.companion_item("aaaaaaaa-1").map(|i| i.status), Some(ClipStatus::Done));
    assert_eq!(core.companion_item("aaaaaaaa-5").map(|i| i.status), Some(ClipStatus::Error));
    core.shutdown();
    *x::FX_API.write() = None;
}
