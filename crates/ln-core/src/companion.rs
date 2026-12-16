//! The Android companion app (`docs/companion-api.md`): recordings and shared links from the
//! phone become notes here; the phone reads notes, but never changes them.
//!
//! Every upload carries an id chosen by the phone. The ids and their outcome are kept in
//! `<data>/companion/items.json`, so a resent upload never makes a second note, also after a
//! restart. Work that was running when the app quit is forgotten; the phone then sends again.

use crate::clip::{ClipKind, ClipRequest, ClipStage, ClipStatus, x, youtube};
use crate::events::tr;
use crate::{Core, CoreEvent, SearchFilter};
use chrono::{DateTime, FixedOffset, Local};
use ln_notes::{FrontMatter, Note, atomic_write, recording_file_name, sanitize_title, unique_path};
use parking_lot::Mutex;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::sync::Arc;

/// Finished items remembered for resends.
const KEEP_ITEMS: usize = 5000;
/// Shared text saved as a note.
const MAX_TEXT_BYTES: usize = 1024 * 1024;
/// Images served to the phone.
const MAX_FILE_BYTES: u64 = 50 * 1024 * 1024;
/// Notes served to the phone.
const MAX_NOTE_BYTES: u64 = 10 * 1024 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ItemKind {
    Audio,
    Share,
}

/// One upload from the phone and what became of it.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct CompanionItem {
    pub id: String,
    pub kind: ItemKind,
    pub status: ClipStatus,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub stage: Option<ClipStage>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub progress: Option<f32>,
    /// Absolute path of the note (made relative for the phone).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub path: Option<PathBuf>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// Unix seconds of the last change.
    #[serde(default)]
    pub updated: i64,
}

/// `POST /v1/share` body.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct ShareRequest {
    pub id: String,
    #[serde(default)]
    pub url: Option<String>,
    #[serde(default)]
    pub text: Option<String>,
    #[serde(default)]
    pub title: Option<String>,
}

/// A note in the phone's list.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct NoteSummary {
    /// Relative to the notes folder, `/`-separated.
    pub path: String,
    pub title: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub created: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub snippet: Option<String>,
}

/// `GET /v1/note`.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct NoteContent {
    pub path: String,
    pub title: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub created: Option<String>,
    pub content: String,
}

/// Outcome of [`Core::companion_begin`].
#[derive(Debug, Clone, PartialEq)]
pub enum Begin {
    /// New (or failed before): the caller does the work.
    Started(CompanionItem),
    /// Already done or in progress: nothing to do.
    Known(CompanionItem),
}

#[derive(Default)]
pub(crate) struct CompanionState {
    /// Loaded on first use.
    items: Mutex<Option<BTreeMap<String, CompanionItem>>>,
    /// Uploaded audio is transcribed one file at a time.
    audio: Mutex<()>,
}

/// 8–64 characters of `[A-Za-z0-9-]` (a UUID).
pub fn valid_item_id(id: &str) -> bool {
    (8..=64).contains(&id.len()) && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
}

/// The first http(s) link in shared text, without trailing punctuation.
pub fn first_url(text: &str) -> Option<String> {
    let start = text.find("https://").or_else(|| text.find("http://"))?;
    let rest = &text[start..];
    let end = rest.find(|c: char| c.is_whitespace() || matches!(c, '<' | '>' | '"' | '«' | '»' | '“' | '”')).unwrap_or(rest.len());
    let url = rest[..end].trim_end_matches(['.', ',', ';', ':', '!', '?', ')', ']', '\'']);
    (url.len() > "https://".len()).then(|| url.to_string())
}

/// `path` relative to `root`, `/`-separated.
fn rel(root: &Path, path: &Path) -> String {
    let root = root.canonicalize().unwrap_or_else(|_| root.to_path_buf());
    let path = path.canonicalize().unwrap_or_else(|_| path.to_path_buf());
    match path.strip_prefix(&root) {
        Ok(r) => r.components().map(|c| c.as_os_str().to_string_lossy()).collect::<Vec<_>>().join("/"),
        Err(_) => path.to_string_lossy().into_owned(),
    }
}

fn now() -> i64 {
    chrono::Utc::now().timestamp()
}

/// Content type of an image by its extension.
pub fn image_mime(path: &Path) -> &'static str {
    match path.extension().and_then(|e| e.to_str()).map(str::to_ascii_lowercase).as_deref() {
        Some("png") => "image/png",
        Some("jpg" | "jpeg") => "image/jpeg",
        Some("gif") => "image/gif",
        Some("webp") => "image/webp",
        Some("svg") => "image/svg+xml",
        Some("bmp") => "image/bmp",
        _ => "application/octet-stream",
    }
}

impl Core {
    fn companion_dir(&self) -> PathBuf {
        self.paths.data_dir.join("companion")
    }

    /// Where uploaded audio waits until it is transcribed.
    pub(crate) fn companion_uploads_dir(&self) -> PathBuf {
        self.companion_dir().join("uploads")
    }

    fn with_items<R>(&self, f: impl FnOnce(&mut BTreeMap<String, CompanionItem>) -> R) -> R {
        let mut g = self.companion.items.lock();
        let items = g.get_or_insert_with(|| {
            let file = self.companion_dir().join("items.json");
            let mut map: BTreeMap<String, CompanionItem> =
                std::fs::read(&file).ok().and_then(|b| serde_json::from_slice(&b).ok()).unwrap_or_default();
            // Work that ran when the app quit is lost: forget it, so the phone sends again.
            map.retain(|_, i| i.status != ClipStatus::Pending);
            // Their uploads, too.
            let _ = std::fs::remove_dir_all(self.companion_uploads_dir());
            map
        });
        f(items)
    }

    fn save_items(&self) {
        let snapshot = self.with_items(|items| {
            if items.len() > KEEP_ITEMS {
                let mut by_age: Vec<(i64, String)> = items.iter().map(|(k, v)| (v.updated, k.clone())).collect();
                by_age.sort();
                for (_, k) in by_age.into_iter().take(items.len() - KEEP_ITEMS) {
                    items.remove(&k);
                }
            }
            let finished: BTreeMap<&String, &CompanionItem> = items.iter().filter(|(_, i)| i.status != ClipStatus::Pending).collect();
            serde_json::to_string(&finished).unwrap_or_default()
        });
        let dir = self.companion_dir();
        let _ = std::fs::create_dir_all(&dir);
        if let Err(e) = atomic_write(&dir.join("items.json"), &snapshot) {
            tracing::warn!("companion: saving items: {e}");
        }
    }

    pub fn companion_item(&self, id: &str) -> Option<CompanionItem> {
        self.with_items(|items| items.get(id).cloned())
    }

    /// Claims `id` for new work unless it is done or in progress. A failed item starts again.
    pub fn companion_begin(&self, id: &str, kind: ItemKind) -> Begin {
        self.with_items(|items| match items.get(id) {
            Some(i) if i.status != ClipStatus::Error => Begin::Known(i.clone()),
            _ => {
                let item = CompanionItem {
                    id: id.to_string(),
                    kind,
                    status: ClipStatus::Pending,
                    stage: Some(ClipStage::Queued),
                    progress: None,
                    path: None,
                    title: None,
                    error: None,
                    updated: now(),
                };
                items.insert(id.to_string(), item.clone());
                Begin::Started(item)
            }
        })
    }

    /// Drops a claim whose upload broke off, so a resend starts over.
    pub fn companion_forget(&self, id: &str) {
        self.with_items(|items| {
            if items.get(id).is_some_and(|i| i.status == ClipStatus::Pending) {
                items.remove(id);
            }
        });
    }

    fn companion_update(&self, id: &str, stage: ClipStage, progress: Option<f32>) {
        self.with_items(|items| {
            if let Some(i) = items.get_mut(id) {
                i.stage = Some(stage);
                i.progress = progress;
                i.updated = now();
            }
        });
    }

    fn companion_finish(&self, id: &str, result: Result<(PathBuf, String), String>) {
        self.with_items(|items| {
            if let Some(i) = items.get_mut(id) {
                i.stage = None;
                i.progress = None;
                i.updated = now();
                match result {
                    Ok((path, title)) => {
                        i.status = ClipStatus::Done;
                        i.path = Some(path);
                        i.title = Some(title);
                        i.error = None;
                    }
                    Err(e) => {
                        i.status = ClipStatus::Error;
                        i.error = Some(e);
                    }
                }
            }
        });
        self.save_items();
    }

    /// The item as the phone sees it (path relative to the notes folder).
    pub fn companion_item_json(&self, item: &CompanionItem) -> serde_json::Value {
        let mut v = serde_json::to_value(item).unwrap_or_default();
        if let Some(p) = &item.path {
            v["path"] = serde_json::json!(rel(&self.notes_dir(), p));
        }
        if let Some(o) = v.as_object_mut() {
            o.remove("updated");
        }
        v
    }

    // ---- audio ---------------------------------------------------------------------------

    /// Transcribes an uploaded recording (claimed with [`Self::companion_begin`]) into a note in
    /// the background, then deletes the file.
    pub fn companion_audio(self: &Arc<Self>, id: String, recorded_at: Option<DateTime<FixedOffset>>, file: PathBuf) {
        let me = self.clone();
        let job = id.clone();
        let spawned = std::thread::Builder::new().name("ln-companion-audio".into()).spawn(move || {
            let result = {
                let _one_at_a_time = me.companion.audio.lock();
                me.audio_note(&id, recorded_at.unwrap_or_else(|| Local::now().fixed_offset()), &file)
            };
            let _ = std::fs::remove_file(&file);
            let ui = me.ui_language();
            match &result {
                Ok((path, title)) => {
                    tracing::info!("companion: recording {id} saved as {}", path.display());
                    me.emit(CoreEvent::Notice(format!(
                        "{} {title}",
                        tr(ui, "Aufnahme vom Handy gespeichert:", "Recording from the phone saved:")
                    )));
                }
                Err(e) => tracing::warn!("companion: recording {id}: {e}"),
            }
            me.companion_finish(&id, result);
        });
        if let Err(e) = spawned {
            self.companion_finish(&job, Err(e.to_string()));
        }
    }

    fn audio_note(self: &Arc<Self>, id: &str, created: DateTime<FixedOffset>, file: &Path) -> Result<(PathBuf, String), String> {
        let ui = self.ui_language();
        let ffmpeg = youtube::find_tool("ffmpeg").ok_or_else(|| {
            tr(
                ui,
                "ffmpeg ist auf dem Rechner nicht installiert (z. B. „pacman -S ffmpeg“). Danach erneut senden.",
                "ffmpeg is not installed on the computer (e.g. `pacman -S ffmpeg`). Send again afterwards.",
            )
        })?;
        self.companion_update(id, ClipStage::Converting, None);
        let wav = file.with_extension("wav");
        let _cleanup = RemoveOnDrop(wav.clone());
        let out = std::process::Command::new(&ffmpeg)
            .args(["-nostdin", "-hide_banner", "-loglevel", "error", "-y", "-i"])
            .arg(file)
            .args(["-vn", "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le"])
            .arg(&wav)
            .output()
            .map_err(|e| format!("ffmpeg: {e}"))?;
        if !out.status.success() {
            let err = String::from_utf8_lossy(&out.stderr);
            tracing::warn!("companion: ffmpeg failed for {id}: {}", err.trim());
            return Err(tr(ui, "Die Tondatei konnte nicht gelesen werden.", "Couldn't read the audio file."));
        }
        let duration_ms = hound::WavReader::open(&wav).ok().map(|r| r.duration() as u64 * 1000 / r.spec().sample_rate.max(1) as u64);
        let stage = |s: ClipStage, p: Option<f32>| self.companion_update(id, s, p);
        let (segments, transcriber, _) = self.transcribe_wav_segments(&wav, None, ln_types::Channel::Me, &stage)?;
        stage(ClipStage::Writing, None);
        let mut note = Note::new_recording(ulid::Ulid::new().to_string(), created, &transcriber, ui);
        if let Some(f) = note.front.as_mut() {
            f.duration = duration_ms.map(ln_notes::format_timestamp);
        }
        note.set_transcript(&segments, ui);
        let mut path = unique_path(&self.notes_dir().join(recording_file_name(&created, None, ui)), None);
        if let Some(dir) = path.parent() {
            std::fs::create_dir_all(dir).map_err(|e| e.to_string())?;
        }
        atomic_write(&path, &note.render()).map_err(|e| e.to_string())?;
        self.emit(CoreEvent::NotesChanged);
        self.emit(CoreEvent::NoteFileChanged(path.clone()));
        self.indexer.kick();
        if self.settings().notes.auto_summary {
            stage(ClipStage::Summarizing, None);
            if let Some(p) = crate::summary::summarize(self, &path) {
                path = p;
            }
        }
        self.classify_note(&path);
        let title = std::fs::read_to_string(&path)
            .ok()
            .and_then(|t| Note::parse(&t).ok())
            .and_then(|n| n.title())
            .filter(|t| !t.trim().is_empty())
            .unwrap_or_else(|| path.file_stem().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default());
        Ok((path, title))
    }

    // ---- shared links and text -----------------------------------------------------------

    /// Saves a shared link (a post on X, a YouTube video, a web page) or text as a note in the
    /// background. Returns the item's status; a known id does nothing.
    pub fn companion_share(self: &Arc<Self>, req: ShareRequest) -> Result<(CompanionItem, bool), String> {
        if !valid_item_id(&req.id) {
            return Err("id must be 8–64 characters of A–Z, a–z, 0–9 and -".into());
        }
        let text = req.text.as_deref().map(str::trim).filter(|t| !t.is_empty()).map(str::to_string);
        if text.as_ref().is_some_and(|t| t.len() > MAX_TEXT_BYTES) {
            return Err("text is larger than 1 MB".into());
        }
        let url =
            req.url.as_deref().map(str::trim).filter(|u| !u.is_empty()).map(str::to_string).or_else(|| text.as_deref().and_then(first_url));
        if let Some(u) = &url
            && !(u.starts_with("https://") || u.starts_with("http://"))
        {
            return Err("url must be an http(s) URL".into());
        }
        if url.is_none() && text.is_none() {
            return Err("nothing to save: url and text are empty".into());
        }
        let item = match self.companion_begin(&req.id, ItemKind::Share) {
            Begin::Known(i) => return Ok((i, false)),
            Begin::Started(i) => i,
        };
        let me = self.clone();
        let id = req.id.clone();
        let title = req.title.clone().map(|t| t.split_whitespace().collect::<Vec<_>>().join(" ")).filter(|t| !t.is_empty());
        std::thread::Builder::new()
            .name("ln-companion-share".into())
            .spawn(move || {
                let result = match &url {
                    Some(u) => me.share_link(&id, u, title, text),
                    None => me.text_note(title, text.unwrap_or_default(), None),
                };
                me.companion_finish(&id, result);
            })
            .map_err(|e| e.to_string())?;
        Ok((item, true))
    }

    fn share_link(self: &Arc<Self>, id: &str, url: &str, title: Option<String>, text: Option<String>) -> Result<(PathBuf, String), String> {
        let ui = self.ui_language();
        let stage = |s: ClipStage, p: Option<f32>| self.companion_update(id, s, p);
        let mut req = ClipRequest {
            kind: ClipKind::Page,
            url: url.to_string(),
            title: title.clone().filter(|t| !t.starts_with("http")),
            site_name: None,
            byline: None,
            lang: None,
            text: None,
            html: None,
            selection: None,
            youtube: None,
        };
        let attempt = (|| {
            if youtube::video_id_from_url(url).is_some() {
                req.kind = ClipKind::Youtube;
            } else if x::status_id(url).is_some() {
                req.kind = ClipKind::Post;
            } else {
                stage(ClipStage::Fetching, None);
                let page = self.runtime().block_on(crate::mcp::fetch_page(url))?;
                req.title = req.title.clone().or(page.title);
                req.lang = page.lang;
                req.text = Some(page.text).filter(|t| !t.trim().is_empty());
                if req.text.is_none() {
                    return Err(tr(ui, "Die Seite enthält keinen lesbaren Text.", "The page has no readable text."));
                }
            }
            self.clip_now(req.clone(), &stage)
        })();
        match attempt {
            Ok(r) => Ok(r),
            // Keep the link anyway; the reason stands in the note.
            Err(e) => {
                tracing::warn!("companion: {url}: {e}; saving the link only");
                let mut body = format!("<{url}>\n");
                if let Some(t) = text.as_deref().filter(|t| t.trim() != url) {
                    body.push_str(&format!("\n{t}\n"));
                }
                body.push_str(&format!("\n> {} {e}\n", tr(ui, "Inhalt nicht geladen:", "Content not loaded:")));
                let title = title.filter(|t| !t.starts_with("http")).unwrap_or_else(|| crate::clip::render::host(url));
                self.text_note(Some(title), body, Some(url))
            }
        }
    }

    /// A note with the given text, filed like recordings (`YYYY/MM/…`) so it shows under today.
    fn text_note(self: &Arc<Self>, title: Option<String>, text: String, source: Option<&str>) -> Result<(PathBuf, String), String> {
        let ui = self.ui_language();
        let created = Local::now().fixed_offset();
        let title = title.unwrap_or_else(|| {
            let first = text.lines().map(str::trim).find(|l| !l.is_empty()).unwrap_or("");
            let t: String = first.trim_start_matches('#').trim().chars().take(80).collect();
            if t.is_empty() { tr(ui, "Notiz vom Handy", "Note from the phone") } else { t }
        });
        let front = FrontMatter {
            id: Some(ulid::Ulid::new().to_string()),
            title: Some(title.clone()),
            created: Some(created),
            source: source.map(str::to_string),
            app: Some(format!("live-notes/{} (android)", env!("CARGO_PKG_VERSION"))),
            ..Default::default()
        };
        let body = text.replace("<!-- ln:", "&lt;!-- ln:");
        let preamble = format!("# {title}\n\n{}\n", body.trim_end());
        let note = Note { front: Some(front), preamble, sections: vec![] }.render();
        let name = sanitize_title(&title);
        let name = if name.is_empty() { "Notiz".to_string() } else { name };
        let path = unique_path(&self.notes_dir().join(recording_file_name(&created, Some(&name), ui)), None);
        if let Some(dir) = path.parent() {
            std::fs::create_dir_all(dir).map_err(|e| e.to_string())?;
        }
        atomic_write(&path, &note).map_err(|e| e.to_string())?;
        self.emit(CoreEvent::NotesChanged);
        self.emit(CoreEvent::NoteFileChanged(path.clone()));
        self.indexer.kick();
        self.classify_note(&path);
        Ok((path, title))
    }

    // ---- reading -------------------------------------------------------------------------

    /// Newest notes, or search results for `query`; only notes inside the notes folder.
    pub fn companion_notes(&self, query: Option<&str>, limit: usize) -> Vec<NoteSummary> {
        let root = self.notes_dir();
        let fmt = |t: i64| DateTime::from_timestamp(t, 0).map(|d| d.with_timezone(&Local).fixed_offset().to_rfc3339());
        match query.map(str::trim).filter(|q| !q.is_empty()) {
            None => self
                .list_notes()
                .into_iter()
                .take(limit)
                .map(|n| NoteSummary {
                    path: rel(&root, &n.path),
                    title: n.title,
                    created: fmt(n.created.unwrap_or(n.modified)),
                    snippet: None,
                })
                .collect(),
            Some(q) => {
                let filter = SearchFilter { path_prefix: Some(root.clone()), ..Default::default() };
                self.search_files(q, &filter, limit)
                    .into_iter()
                    .filter(|h| h.path.starts_with(&root) && h.path.extension().is_some_and(|e| e == "md"))
                    .map(|h| NoteSummary { path: rel(&root, &h.path), title: h.title, created: None, snippet: Some(h.snippet) })
                    .collect()
            }
        }
    }

    /// One note as Markdown; `path` is relative to the notes folder.
    pub fn companion_note(&self, path: &str) -> Result<NoteContent, String> {
        let root = self.notes_dir();
        let file = crate::mcp::resolve_note(&root, path)?;
        if std::fs::metadata(&file).map(|m| m.len()).unwrap_or(0) > MAX_NOTE_BYTES {
            return Err(format!("{path} is larger than 10 MB"));
        }
        let content = std::fs::read_to_string(&file).map_err(|e| e.to_string())?;
        let note = Note::parse(&content).unwrap_or_default();
        let title = note
            .title()
            .filter(|t| !t.trim().is_empty())
            .unwrap_or_else(|| file.file_stem().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default());
        let created = note.front.as_ref().and_then(|f| f.created).map(|c| c.to_rfc3339());
        Ok(NoteContent { path: rel(&root, &file), title, created, content })
    }

    /// An image inside the notes folder; `path` is relative to it.
    pub fn companion_file(&self, path: &str) -> Result<PathBuf, String> {
        let root = self.notes_dir();
        let given = Path::new(path.trim().trim_start_matches('/'));
        let not_found = || format!("no image at {path}");
        let real = root.join(given).canonicalize().map_err(|_| not_found())?;
        let real_root = root.canonicalize().map_err(|e| e.to_string())?;
        if !real.starts_with(&real_root) {
            return Err(format!("{path} is outside the notes folder"));
        }
        if !real.is_file() || !ln_notes::is_image_path(&real) {
            return Err(not_found());
        }
        if std::fs::metadata(&real).map(|m| m.len()).unwrap_or(0) > MAX_FILE_BYTES {
            return Err(format!("{path} is larger than 50 MB"));
        }
        Ok(real)
    }
}

/// Deletes a temporary file when the work is done, also on errors.
struct RemoveOnDrop(PathBuf);

impl Drop for RemoveOnDrop {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.0);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ids() {
        assert!(valid_item_id("6f1c2a52-9d7e-4c1b-8f7e-2a1d3c4b5e6f"));
        assert!(!valid_item_id("short"));
        assert!(!valid_item_id("../../etc/passwd-xx"));
        assert!(!valid_item_id(&"a".repeat(65)));
    }

    #[test]
    fn urls_in_shared_text() {
        assert_eq!(first_url("Look: https://x.com/a/status/1 via @b").as_deref(), Some("https://x.com/a/status/1"));
        assert_eq!(first_url("(https://example.com/a).").as_deref(), Some("https://example.com/a"));
        assert_eq!(first_url("„Titel“ http://example.com/?q=1”").as_deref(), Some("http://example.com/?q=1"));
        assert_eq!(first_url("no link here"), None);
        assert_eq!(first_url("https://"), None);
    }

    #[test]
    fn mimes() {
        assert_eq!(image_mime(Path::new("a/b.PNG")), "image/png");
        assert_eq!(image_mime(Path::new("a/b.jpeg")), "image/jpeg");
        assert_eq!(image_mime(Path::new("a/b")), "application/octet-stream");
    }
}

/// What pairing the phone needs (`docs/companion-api.md`, "Koppeln").
#[derive(Debug, Clone, PartialEq)]
pub enum Pairing {
    /// `livenotes://pair?url=…&token=…` for the QR code, and the address in it.
    Ready { link: String, url: String },
    /// Tailscale is missing or signed out.
    NoTailscale,
    /// The endpoint is off (settings or a taken port).
    EndpointOff,
    /// `tailscale serve` does not forward to the endpoint yet; the command that fixes it.
    NotServed { command: String },
}

impl Core {
    /// Checks Tailscale and the endpoint and returns the pairing link. Runs `tailscale`; call it
    /// off the UI thread or on a click.
    pub fn companion_pairing(&self) -> Pairing {
        // Without a running endpoint here (`live-notes --pair` next to the open app), the
        // configured port is the open app's.
        let s = self.settings().clip;
        let port = match self.clip_server_status() {
            crate::ClipServerStatus::Running { port } => port,
            crate::ClipServerStatus::Off if s.enabled && s.port != 0 => s.port,
            _ => return Pairing::EndpointOff,
        };
        let Some(ts) = youtube::find_tool("tailscale") else { return Pairing::NoTailscale };
        let run = |args: &[&str]| {
            std::process::Command::new(&ts)
                .args(args)
                .output()
                .ok()
                .filter(|o| o.status.success())
                .and_then(|o| serde_json::from_slice::<serde_json::Value>(&o.stdout).ok())
        };
        let Some(status) = run(&["status", "--json"]) else { return Pairing::NoTailscale };
        let name = status["Self"]["DNSName"].as_str().unwrap_or("").trim_end_matches('.').to_string();
        if status["BackendState"].as_str() != Some("Running") || name.is_empty() {
            return Pairing::NoTailscale;
        }
        let served = run(&["serve", "status", "--json"]).is_some_and(|v| serves_port(&v, port));
        if !served {
            return Pairing::NotServed { command: format!("tailscale serve --bg {port}") };
        }
        let url = format!("https://{name}");
        Pairing::Ready { link: pair_link(&url, &self.clip_token()), url }
    }
}

/// `livenotes://pair?url=…&token=…`.
pub fn pair_link(url: &str, token: &str) -> String {
    let enc = |s: &str| form_urlencoded::byte_serialize(s.as_bytes()).collect::<String>();
    format!("livenotes://pair?url={}&token={}", enc(url), enc(token))
}

/// Whether a `tailscale serve status --json` answer forwards HTTPS to `127.0.0.1:<port>`.
fn serves_port(v: &serde_json::Value, port: u16) -> bool {
    let Some(web) = v.get("Web").and_then(|w| w.as_object()) else { return false };
    web.values().filter_map(|site| site.get("Handlers").and_then(|h| h.as_object())).flat_map(|h| h.values()).any(|h| {
        h.get("Proxy").and_then(|p| p.as_str()).is_some_and(|p| {
            let target = p.trim_end_matches('/');
            [format!("http://127.0.0.1:{port}"), format!("http://localhost:{port}")].iter().any(|t| target == t)
        })
    })
}

#[cfg(test)]
mod pairing_tests {
    use super::*;

    #[test]
    fn serve_status() {
        let v = serde_json::json!({"TCP": {"443": {"HTTPS": true}},
            "Web": {"minix.tail1.ts.net:443": {"Handlers": {"/": {"Proxy": "http://127.0.0.1:47823"}}}}});
        assert!(serves_port(&v, 47823));
        assert!(!serves_port(&v, 1234));
        assert!(!serves_port(&serde_json::json!({}), 47823));
        assert_eq!(pair_link("https://minix.tail1.ts.net", "ab12"), "livenotes://pair?url=https%3A%2F%2Fminix.tail1.ts.net&token=ab12");
    }
}
