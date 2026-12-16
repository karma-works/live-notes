//! Note categories: the user names them and gives each a macOS tag colour; a decision model
//! (Jev on OpenRouter, or OpenAI's Decisions API) — or, when no Decisions API key is set, the
//! configured summary/assistant chat model — sorts each note into them. The result lands in the
//! note's front matter (`categories:`), so the Markdown file stays the source of truth, while
//! `ln-index` remembers which categories were already checked for which note text.

use crate::ai::{RoleClient, Unavailable};
use crate::events::tr;
use crate::{Core, CoreEvent};
use ln_ai::{Client, YesNo, prompts};
use ln_notes::{Note, NoteFile, SectionKind, file_fingerprint};
use ln_types::{Category, ChatRole, DecisionProvider, Provider, ProviderKind};
use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::sync::Arc;

/// Text above ~32 KB puts Jev into its slower long-context mode; notes are cut before that.
const MAX_STATE_BYTES: usize = 30_000;
/// Shorter cap for general chat fallback models (keeps local models fast and within context).
const CHAT_MAX_STATE_BYTES: usize = 12_000;

pub(crate) enum Classifier {
    Decisions { client: Client, model: String },
    Chat(RoleClient),
}

enum ClassifierPlan {
    Decisions { provider: Provider, model: String },
    Chat { role: ChatRole, provider_name: String, model_name: String },
}

/// Serialises concurrent classification runs on the same file path so overlapping triggers
/// (e.g. `clip_now` and the background watcher) never fire duplicate model requests.
struct ClassifyGuard<'a> {
    core: &'a Core,
    path: PathBuf,
}

impl<'a> ClassifyGuard<'a> {
    fn acquire(core: &'a Core, path: &Path) -> Self {
        let (lock, cvar) = &core.classifying;
        let mut set = lock.lock();
        while set.contains(path) {
            cvar.wait(&mut set);
        }
        set.insert(path.to_path_buf());
        ClassifyGuard { core, path: path.to_path_buf() }
    }
}

impl Drop for ClassifyGuard<'_> {
    fn drop(&mut self) {
        let (lock, cvar) = &self.core.classifying;
        lock.lock().remove(&self.path);
        cvar.notify_all();
    }
}

impl Core {
    fn decisions_target(&self, id: &str) -> Result<(Provider, String), Unavailable> {
        let s = self.settings();
        let p = s.provider(id).cloned().ok_or(Unavailable::ModelMissing)?;
        if s.privacy.offline_mode {
            return Err(Unavailable::Offline);
        }
        if !self.has_api_key(id) {
            return Err(Unavailable::NoKey(p.name.clone()));
        }
        if self.cost_limit_reached() {
            return Err(Unavailable::CostLimit);
        }
        let model = if id == "openrouter" { s.categories.openrouter_model.clone() } else { s.categories.openai_model.clone() };
        Ok((p, model))
    }

    /// Checks whether `role` can classify notes right now without starting `llama-server`.
    fn fallback_role_plan(&self, role: ChatRole) -> Result<(ChatRole, String, String), Unavailable> {
        let s = self.settings();
        let rc = s.roles.get(role);
        let p = s.provider(&rc.provider).ok_or(Unavailable::ModelMissing)?;
        if p.is_cloud && s.privacy.offline_mode {
            return Err(Unavailable::Offline);
        }
        match p.kind {
            ProviderKind::ChatGpt => {
                if !self.chatgpt_ready() {
                    return Err(Unavailable::ChatGptSignedOut);
                }
                let model =
                    self.chatgpt_models().into_iter().find(|m| m.id == rc.model).map(|m| m.name).unwrap_or_else(|| rc.model.clone());
                return Ok((role, p.name.clone(), model));
            }
            ProviderKind::LocalLlama => {
                if self.recording_active() && crate::models::ram_gb() < 16 {
                    return Err(Unavailable::BusyRecording);
                }
                if !self.model_installed(&rc.model) {
                    return Err(Unavailable::ModelMissing);
                }
                if ln_models::find_llama_server().is_none() {
                    return Err(Unavailable::Server("llama-server".into()));
                }
                let model = ln_models::by_id(&rc.model).map(|m| m.display.to_string()).unwrap_or_else(|| rc.model.clone());
                return Ok((role, p.name.clone(), model));
            }
            ProviderKind::OpenRouter | ProviderKind::OpenAi if !self.has_api_key(&p.id) => {
                return Err(Unavailable::NoKey(p.name.clone()));
            }
            _ => {}
        }
        if p.is_cloud && self.cost_limit_reached() {
            return Err(Unavailable::CostLimit);
        }
        Ok((role, p.name.clone(), rc.model.clone()))
    }

    /// Picks the model for category sorting without spawning local servers (safe on the UI thread).
    /// `Auto` prefers OpenRouter's Decisions API, then OpenAI's Decisions API, then falls back to
    /// the configured summary or assistant chat model.
    fn classifier_plan(&self) -> Result<ClassifierPlan, Unavailable> {
        let s = self.settings();
        match s.categories.provider {
            DecisionProvider::OpenRouter => {
                let (provider, model) = self.decisions_target("openrouter")?;
                Ok(ClassifierPlan::Decisions { provider, model })
            }
            DecisionProvider::OpenAi => {
                let (provider, model) = self.decisions_target("openai")?;
                Ok(ClassifierPlan::Decisions { provider, model })
            }
            DecisionProvider::Auto => {
                if let Ok((provider, model)) = self.decisions_target("openrouter") {
                    return Ok(ClassifierPlan::Decisions { provider, model });
                }
                if let Ok((provider, model)) = self.decisions_target("openai") {
                    return Ok(ClassifierPlan::Decisions { provider, model });
                }
                if let Ok((role, provider_name, model_name)) = self.fallback_role_plan(ChatRole::Summary) {
                    return Ok(ClassifierPlan::Chat { role, provider_name, model_name });
                }
                if let Ok((role, provider_name, model_name)) = self.fallback_role_plan(ChatRole::Assistant) {
                    return Ok(ClassifierPlan::Chat { role, provider_name, model_name });
                }
                if s.privacy.offline_mode {
                    return Err(Unavailable::Offline);
                }
                if (self.has_api_key("openrouter") || self.has_api_key("openai")) && self.cost_limit_reached() {
                    return Err(Unavailable::CostLimit);
                }
                let sum_kind = s.provider(&s.roles.get(ChatRole::Summary).provider).map(|p| p.kind);
                let asst_kind = s.provider(&s.roles.get(ChatRole::Assistant).provider).map(|p| p.kind);
                if matches!(sum_kind, Some(ProviderKind::ChatGpt)) || matches!(asst_kind, Some(ProviderKind::ChatGpt)) {
                    return Err(Unavailable::ChatGptSignedOut);
                }
                Err(Unavailable::NoKey("OpenRouter / OpenAI".into()))
            }
        }
    }

    /// Resolves the live classifier client (may start `llama-server` for a local fallback).
    pub(crate) fn classifier(&self) -> Result<Classifier, Unavailable> {
        let s = self.settings();
        match self.classifier_plan()? {
            ClassifierPlan::Decisions { provider, model } => {
                let id = provider.id.clone();
                let mut client = Client::new(provider, self.api_key(&id));
                client.deny_data_collection = s.privacy.openrouter_deny_data_collection;
                Ok(Classifier::Decisions { client, model })
            }
            ClassifierPlan::Chat { role, .. } => self.role(role).map(Classifier::Chat),
        }
    }

    /// Fast, non-blocking check whether automatic category sorting can run right now.
    pub(crate) fn classifier_available(&self) -> bool {
        let s = self.settings();
        s.categories.auto_assign && !s.categories.list.is_empty() && self.classifier_plan().is_ok()
    }

    /// "OpenRouter · typesafe/jev-1.14" (or the active fallback model) when notes can be sorted
    /// now, else why not.
    pub fn decisions_status(&self) -> Result<String, String> {
        match self.classifier_plan() {
            Ok(ClassifierPlan::Decisions { provider, model }) => Ok(format!("{} · {model}", provider.name)),
            Ok(ClassifierPlan::Chat { provider_name, model_name, .. }) => Ok(format!("{provider_name} · {model_name}")),
            Err(u) => Err(self.unavailable_text(&u)),
        }
    }

    fn record_checks(&self, path: &Path, state_h: i64, cats: &[Category]) {
        if cats.is_empty() {
            return;
        }
        let checks: Vec<(String, i64)> = cats.iter().map(|c| (c.name.clone(), category_hash(c))).collect();
        if let Err(e) = self.index.lock().set_note_category_checks(path, state_h, &checks) {
            tracing::warn!("saving category checks for {}: {e}", path.display());
        }
    }

    /// Returns true if `path` has at least one category in `list` that still needs a model call.
    /// Records baseline state without a model call when nothing needs to be asked.
    fn note_needs_model(&self, path: &Path, list: &[Category]) -> bool {
        let Ok(note) = NoteFile::open(path).and_then(|f| f.parse()) else { return false };
        let state = note_state(&note);
        if state.chars().filter(|c| c.is_alphanumeric()).count() < 3 {
            return false;
        }
        let state_h = hash64(state.as_bytes());
        let stored = self.index.lock().note_category_checks(path).unwrap_or_default();
        if note.categories_manual() {
            if stored.is_empty() {
                self.record_checks(path, state_h, list);
                return false;
            }
            return list.iter().any(|c| stored.get(&c.name).map(|(ch, _)| *ch) != Some(category_hash(c)));
        }
        if stored.is_empty() && !note.categories().is_empty() {
            let existing = note.categories();
            if list.iter().all(|c| existing.contains(&c.name)) {
                self.record_checks(path, state_h, list);
                return false;
            }
            return true;
        }
        list.iter().any(|c| stored.get(&c.name) != Some(&(category_hash(c), state_h)))
    }

    /// Background pass over the notes folder: classifies any note that is new, edited, or has
    /// not been checked against newly added categories yet. Skips notes currently open in edit mode.
    pub(crate) fn classify_pending_notes(&self, cancel: &dyn Fn() -> bool) -> Result<usize, String> {
        if !self.classifier_available() {
            return Ok(0);
        }
        let list = self.settings().categories.list;
        let mut updated = 0;
        for n in self.list_notes() {
            if cancel() || self.recording_active() || !self.activities.lock().is_empty() {
                break;
            }
            if self.is_editing_note(&n.path) || !self.note_needs_model(&n.path, &list) {
                continue;
            }
            if let Some(cats) = self.classify_note_now(&n.path, false)?
                && cats != n.categories
            {
                updated += 1;
            }
        }
        Ok(updated)
    }

    /// Sorts a note into the categories in the background, if automatic sorting is on.
    pub fn classify_note(self: &Arc<Self>, path: &Path) {
        let s = self.settings();
        if !s.categories.auto_assign || s.categories.list.is_empty() {
            return;
        }
        let me = self.clone();
        let path = path.to_path_buf();
        std::thread::spawn(move || {
            if let Err(e) = me.classify_note_now(&path, false) {
                tracing::warn!("categories for {}: {e}", path.display());
            }
        });
    }

    /// Explicit "Sort existing notes" action in Settings: re-checks uncategorized automatic notes
    /// and evaluates any unchecked/new categories across all notes. Reports how many notes got
    /// new categories.
    pub fn classify_all_notes(self: &Arc<Self>) {
        let me = self.clone();
        std::thread::spawn(move || {
            let ui = me.ui_language();
            let mut sorted = 0;
            for n in me.list_notes() {
                if me.is_editing_note(&n.path) {
                    continue;
                }
                if n.categories.is_empty()
                    && let Ok(note) = NoteFile::open(&n.path).and_then(|f| f.parse())
                    && !note.categories_manual()
                {
                    let _ = me.index.lock().clear_note_category_checks(&n.path);
                }
                match me.classify_note_now(&n.path, false) {
                    Ok(Some(c)) if !c.is_empty() && c != n.categories => sorted += 1,
                    Ok(_) => {}
                    Err(e) => {
                        me.emit(CoreEvent::Notice(e));
                        return;
                    }
                }
            }
            me.emit(CoreEvent::Notice(tr(
                ui,
                &format!("{sorted} Notizen wurden Kategorien zugeordnet."),
                &format!("{sorted} notes were sorted into categories."),
            )));
        });
    }

    /// Evaluates pending categories for one note and writes any changes into its front matter.
    /// Returns the resulting categories, or `None` when there was nothing to decide (empty note,
    /// no categories, or already evaluated for the current note text and category definitions
    /// unless `force`).
    pub fn classify_note_now(&self, path: &Path, force: bool) -> Result<Option<Vec<String>>, String> {
        let s = self.settings();
        let list = s.categories.list.clone();
        if list.is_empty() {
            return Ok(None);
        }
        let _guard = ClassifyGuard::acquire(self, path);
        let note = NoteFile::open(path).and_then(|f| f.parse()).map_err(|e| e.to_string())?;
        let state = note_state(&note);
        if state.chars().filter(|c| c.is_alphanumeric()).count() < 3 {
            return Ok(None);
        }
        let state_h = hash64(state.as_bytes());
        let stored = self.index.lock().note_category_checks(path).unwrap_or_default();

        let (to_ask, replace_auto): (Vec<Category>, bool) = if force {
            (list.clone(), true)
        } else if note.categories_manual() {
            if stored.is_empty() {
                self.record_checks(path, state_h, &list);
                return Ok(None);
            }
            let new_cats: Vec<Category> =
                list.iter().filter(|c| stored.get(&c.name).map(|(ch, _)| *ch) != Some(category_hash(c))).cloned().collect();
            if new_cats.is_empty() {
                return Ok(None);
            }
            (new_cats, false)
        } else {
            let unchecked: Vec<Category> =
                list.iter().filter(|c| stored.get(&c.name) != Some(&(category_hash(c), state_h))).cloned().collect();
            if unchecked.is_empty() {
                return Ok(None);
            }
            let content_changed = !stored.is_empty() && stored.values().any(|(_, sh)| *sh != state_h);
            if content_changed || (stored.is_empty() && note.categories().is_empty()) {
                (list.clone(), true)
            } else if stored.is_empty() {
                let existing = note.categories();
                let missing: Vec<Category> = list.iter().filter(|c| !existing.contains(&c.name)).cloned().collect();
                if missing.is_empty() {
                    self.record_checks(path, state_h, &list);
                    return Ok(None);
                }
                (missing, false)
            } else {
                (unchecked, false)
            }
        };

        let note_id = note.front.as_ref().and_then(|f| f.id.clone());
        let matched = self.ask_categories(&to_ask, &state, s.categories.threshold, note_id.as_deref())?;
        tracing::info!(
            "categories for {} (asked {:?}, replace={replace_auto}): matched {:?}",
            path.display(),
            to_ask.iter().map(|c| &c.name).collect::<Vec<_>>(),
            matched
        );

        // Re-read right before writing: the user may have edited meanwhile.
        let mut nf = NoteFile::open(path).map_err(|e| e.to_string())?;
        let mut current = nf.parse().map_err(|e| e.to_string())?;
        if current.categories_manual() && !force && replace_auto {
            return Ok(None);
        }
        let asked_names: HashSet<&str> = to_ask.iter().map(|c| c.name.as_str()).collect();
        let cur_cats = current.categories();
        let manual = current.categories_manual() && !force;

        let mut final_cats: Vec<String> = if replace_auto {
            list.iter().filter(|c| matched.contains(c.name.as_str())).map(|c| c.name.clone()).collect()
        } else {
            list.iter()
                .filter(|c| {
                    let had = cur_cats.iter().any(|x| x == &c.name);
                    if asked_names.contains(c.name.as_str()) { matched.contains(c.name.as_str()) || (manual && had) } else { had }
                })
                .map(|c| c.name.clone())
                .collect()
        };
        // Categories the user typed by hand that are not in the list always stay.
        for c in cur_cats {
            if !list.iter().any(|x| x.name == c) && !final_cats.contains(&c) {
                final_cats.push(c);
            }
        }

        if force {
            let _ = self.index.lock().clear_note_category_checks(path);
            self.record_checks(path, state_h, &list);
        } else if stored.is_empty() {
            self.record_checks(path, state_h, &list);
        } else {
            self.record_checks(path, state_h, &to_ask);
        }

        if current.categories() != final_cats || (force && current.categories_manual()) {
            current.set_categories_manual(final_cats.clone(), manual);
            nf.text = current.render();
            nf.save(true).map_err(|e| e.to_string())?;
            self.emit(CoreEvent::NoteFileChanged(path.to_path_buf()));
            self.emit(CoreEvent::NotesChanged);
        }
        Ok(Some(final_cats))
    }

    fn ask_categories(&self, to_ask: &[Category], state: &str, threshold: f32, note_id: Option<&str>) -> Result<HashSet<String>, String> {
        let ui = self.ui_language();
        match self.classifier().map_err(|u| self.unavailable_text(&u))? {
            Classifier::Decisions { client, model } => {
                let qs = questions(to_ask);
                let d =
                    self.runtime().block_on(async { client.decide_yes_no(&model, state, &qs).await }).map_err(|e| e.user_message(ui))?;
                self.costs.record_chat(&client.provider().id, &model, "categories", note_id, &d.usage);
                Ok(to_ask.iter().zip(&d.yes).filter(|(_, (_, p))| *p >= threshold).map(|(c, _)| c.name.clone()).collect())
            }
            Classifier::Chat(role) => {
                let pairs: Vec<(String, String)> = to_ask.iter().map(|c| (c.name.clone(), c.hint.clone())).collect();
                let short_state = truncate_utf8(state, CHAT_MAX_STATE_BYTES);
                let msgs = prompts::classify_categories(&pairs, short_state);
                let reply = self.chat_once(&role, msgs, true, "categories", note_id)?;
                let indices = prompts::parse_category_choices(&reply, &pairs).ok_or_else(|| {
                    tr(ui, "Die Kategorien-Antwort des Modells konnte nicht gelesen werden.", "Couldn't read the model's category answer.")
                })?;
                Ok(indices.into_iter().filter_map(|i| to_ask.get(i).map(|c| c.name.clone())).collect())
            }
        }
    }
}

impl Core {
    /// Sets a note's categories by hand. Existing categories are marked as evaluated so manual
    /// removals stay respected; newly added categories will still be checked automatically.
    pub fn set_note_categories(&self, path: &Path, categories: Vec<String>) -> Result<(), String> {
        let mut nf = NoteFile::open(path).map_err(|e| e.to_string())?;
        let mut note = nf.parse().map_err(|e| e.to_string())?;
        let state_h = hash64(note_state(&note).as_bytes());
        let list = self.settings().categories.list;
        if note.categories() == categories && note.categories_manual() {
            self.record_checks(path, state_h, &list);
            return Ok(());
        }
        note.set_categories_manual(categories, true);
        nf.text = note.render();
        nf.save(true).map_err(|e| e.to_string())?;
        self.record_checks(path, state_h, &list);
        self.emit(CoreEvent::NoteFileChanged(path.to_path_buf()));
        self.emit(CoreEvent::NotesChanged);
        Ok(())
    }

    /// Adds or removes one category on a note by hand.
    pub fn toggle_note_category(&self, path: &Path, name: &str) -> Result<(), String> {
        let note = NoteFile::open(path).and_then(|f| f.parse()).map_err(|e| e.to_string())?;
        let mut cats = note.categories();
        match cats.iter().position(|c| c == name) {
            Some(i) => {
                cats.remove(i);
            }
            None => cats.push(name.to_string()),
        }
        self.set_note_categories(path, cats)
    }

    /// Adds a category by hand if the note doesn't have it yet (drag and drop).
    pub fn add_note_category(&self, path: &Path, name: &str) -> Result<(), String> {
        let note = NoteFile::open(path).and_then(|f| f.parse()).map_err(|e| e.to_string())?;
        if note.categories().iter().any(|c| c == name) {
            return Ok(());
        }
        let mut cats = note.categories();
        cats.push(name.to_string());
        self.set_note_categories(path, cats)
    }

    /// Hands a note back to automatic sorting and sorts it now, in the background.
    pub fn reclassify_note(self: &Arc<Self>, path: &Path) {
        let me = self.clone();
        let path = path.to_path_buf();
        std::thread::spawn(move || {
            if let Err(e) = me.classify_note_now(&path, true) {
                me.emit(CoreEvent::Notice(e));
            }
        });
    }

    /// Adds a category with the next free colour. Returns false when the name is empty or taken.
    /// Existing notes are automatically checked for the new category in the background.
    pub fn add_category(&self, name: &str) -> bool {
        self.add_category_with_hint(name, "")
    }

    /// Like [`Core::add_category`], with an optional hint for the model.
    pub fn add_category_with_hint(&self, name: &str, hint: &str) -> bool {
        let name = name.trim().to_string();
        let hint = hint.trim().to_string();
        if name.is_empty() || self.settings().categories.list.iter().any(|c| c.name.eq_ignore_ascii_case(&name)) {
            return false;
        }
        self.update_settings(|s| {
            let color = s.categories.next_color();
            s.categories.list.push(Category { name, color, hint });
        });
        true
    }

    /// Removes a category from the list. Notes keep the name in their front matter, so adding
    /// the category again brings them back.
    pub fn remove_category(&self, name: &str) {
        self.update_settings(|s| s.categories.list.retain(|c| c.name != name));
    }

    /// Switches a category to the next tag colour.
    pub fn cycle_category_color(&self, name: &str) {
        self.update_settings(|s| {
            if let Some(c) = s.categories.list.iter_mut().find(|c| c.name == name) {
                c.color = c.color.next();
            }
        });
    }
}

/// One yes/no question per category, keyed `c0`, `c1`, … in list order.
pub(crate) fn questions(list: &[Category]) -> Vec<YesNo> {
    list.iter()
        .enumerate()
        .map(|(i, c)| {
            let name = c.name.trim();
            let hint = c.hint.trim();
            let about = if hint.is_empty() { format!("\"{name}\"") } else { format!("\"{name}\" ({hint})") };
            YesNo {
                name: format!("c{i}"),
                instructions: format!(
                    "Does this personal note belong to the category {about}? The note can be in any language (German, English, Chinese, French, Spanish …)."
                ),
                yes: format!("The note is mainly or to a substantial part about {about}."),
                no: format!("The note is about something else, or mentions {about} only in passing."),
            }
        })
        .collect()
}

/// What the model reads: title, the user's text and sections, then the transcript without
/// timestamps; cut to [`MAX_STATE_BYTES`].
pub(crate) fn note_state(note: &Note) -> String {
    let mut s = String::new();
    if let Some(t) = note.title().filter(|t| !t.trim().is_empty()) {
        s.push_str(&format!("Title: {}\n\n", t.trim()));
    }
    s.push_str(note.preamble.trim());
    for sec in note.sections.iter().filter(|x| x.kind != SectionKind::Transcript) {
        if !sec.body.trim().is_empty() {
            s.push_str(&format!("\n\n{}\n{}", sec.heading, sec.body.trim()));
        }
    }
    let speakers = note.speakers();
    let lines = note.transcript_lines();
    if !lines.is_empty() {
        s.push_str("\n\nTranscript:\n");
        for l in lines {
            let who = l.channel(&speakers).map(|c| c.id().to_string()).unwrap_or_else(|| l.label.clone());
            s.push_str(&format!("{who}: {}\n", l.text));
        }
    }
    truncate_utf8(&s, MAX_STATE_BYTES).trim().to_string()
}

fn truncate_utf8(s: &str, max_bytes: usize) -> &str {
    if s.len() <= max_bytes {
        return s;
    }
    let mut end = max_bytes;
    while !s.is_char_boundary(end) {
        end -= 1;
    }
    &s[..end]
}

fn hash64(bytes: &[u8]) -> i64 {
    let fp = file_fingerprint(bytes);
    i64::from_le_bytes(fp[..8].try_into().expect("8 bytes"))
}

fn category_hash(c: &Category) -> i64 {
    let mut buf = Vec::with_capacity(c.name.len() + c.hint.len() + 1);
    buf.extend_from_slice(c.name.trim().as_bytes());
    buf.push(0);
    buf.extend_from_slice(c.hint.trim().as_bytes());
    hash64(&buf)
}

#[cfg(test)]
mod tests {
    use super::*;
    use ln_types::TagColor;

    #[test]
    fn state_skips_markers_and_timestamps() {
        let text = "---\nid: X\ntitle: Kurs\ncategories:\n- Alt\n---\n\n<!-- ln:notes -->\n## Meine Notizen\n- 声调 üben\n\n<!-- ln:transcript -->\n## Transkript\n[00:00:03] Ich (de): Wie spricht man das aus?\n";
        let n = Note::parse(text).unwrap();
        let s = note_state(&n);
        assert!(s.starts_with("Title: Kurs"));
        assert!(s.contains("声调 üben"));
        assert!(s.contains("me: Wie spricht man das aus?"));
        assert!(!s.contains("00:00:03") && !s.contains("ln:") && !s.contains("Alt"));
        let long = Note::parse(&"汉".repeat(20_000)).unwrap();
        assert!(note_state(&long).len() <= MAX_STATE_BYTES);
    }

    #[test]
    fn one_question_per_category_and_deterministic_hashes() {
        let list = vec![
            Category { name: "Chinesisch-Kurs".into(), color: TagColor::Red, hint: String::new() },
            Category { name: "Arztagent".into(), color: TagColor::Blue, hint: "Ideen für neue Anforderungen".into() },
        ];
        let q = questions(&list);
        assert_eq!(q.len(), 2);
        assert_eq!(q[1].name, "c1");
        assert!(q[1].instructions.contains("\"Arztagent\" (Ideen für neue Anforderungen)"));
        assert_ne!(category_hash(&list[0]), category_hash(&list[1]));
        let edited_hint = Category { hint: "anderer Hinweis".into(), ..list[1].clone() };
        assert_ne!(category_hash(&list[1]), category_hash(&edited_hint));
    }
}
