//! Posts on X (Twitter): text, author, date, quoted post and images (`docs/companion-api.md`).
//!
//! X shows nothing without a login, so the post comes from the public fxtwitter API
//! (`api.fxtwitter.com/status/<id>`), and from X's own oEmbed endpoint (text only) when that
//! fails. Images are downloaded into the note's `assets/` folder, because links to them expire.

use serde_json::Value;

/// Answers of the post APIs.
const API_LIMIT: usize = 2 * 1024 * 1024;
/// One image.
pub(crate) const IMAGE_LIMIT: usize = 25 * 1024 * 1024;
/// At most this many images per post (X allows four, plus the quoted post's).
pub(crate) const MAX_IMAGES: usize = 8;

/// The numeric id of a post link on X/Twitter (also fxtwitter-style mirrors), else `None`.
pub fn status_id(url: &str) -> Option<String> {
    let rest = url.trim().strip_prefix("https://").or_else(|| url.trim().strip_prefix("http://"))?;
    let (host, path) = rest.split_once('/')?;
    let host = host.to_ascii_lowercase();
    let host = host.strip_prefix("www.").unwrap_or(&host);
    let host = host.strip_prefix("mobile.").unwrap_or(host);
    if !matches!(host, "x.com" | "twitter.com" | "fxtwitter.com" | "vxtwitter.com" | "fixupx.com" | "fixvx.com") {
        return None;
    }
    let path = path.split(['?', '#']).next().unwrap_or("");
    let parts: Vec<&str> = path.split('/').filter(|p| !p.is_empty()).collect();
    // `/<user>/status/<id>`, `/i/web/status/<id>`, `/i/status/<id>`, also `/statuses/`.
    let i = parts.iter().position(|p| *p == "status" || *p == "statuses")?;
    let id = parts.get(i + 1)?;
    (!id.is_empty() && id.len() <= 25 && id.bytes().all(|b| b.is_ascii_digit())).then(|| id.to_string())
}

/// What a note shows of a post.
#[derive(Debug, Clone, PartialEq, Default)]
pub(crate) struct Post {
    pub url: String,
    pub author: Option<String>,
    pub handle: Option<String>,
    /// Unix seconds.
    pub posted: Option<i64>,
    pub lang: Option<String>,
    pub text: String,
    /// Image URLs with alt text; for videos the preview image.
    pub images: Vec<Image>,
    /// The post has a video (only its preview image is saved).
    pub has_video: bool,
    pub quote: Option<Box<Post>>,
}

#[derive(Debug, Clone, PartialEq)]
pub(crate) struct Image {
    pub url: String,
    pub alt: String,
}

fn s(v: &Value, key: &str) -> Option<String> {
    v.get(key).and_then(Value::as_str).map(str::trim).filter(|x| !x.is_empty()).map(str::to_string)
}

/// The `tweet` object of an fxtwitter answer.
pub(crate) fn parse_fx(v: &Value) -> Option<Post> {
    if v.get("code").and_then(Value::as_i64).is_some_and(|c| c != 200) {
        return None;
    }
    parse_fx_post(v.get("tweet")?)
}

fn parse_fx_post(t: &Value) -> Option<Post> {
    let author = t.get("author");
    let mut post = Post {
        url: s(t, "url")?,
        author: author.and_then(|a| s(a, "name")),
        handle: author.and_then(|a| s(a, "screen_name")),
        posted: t.get("created_timestamp").and_then(Value::as_i64),
        lang: s(t, "lang").filter(|l| l != "zxx" && l != "und"),
        text: s(t, "text").unwrap_or_default(),
        ..Default::default()
    };
    let media = t.get("media").and_then(|m| m.get("all")).and_then(Value::as_array).cloned().unwrap_or_default();
    for m in &media {
        match m.get("type").and_then(Value::as_str) {
            Some("photo") => {
                if let Some(url) = s(m, "url") {
                    post.images.push(Image { url, alt: s(m, "altText").unwrap_or_default() });
                }
            }
            Some("video" | "gif") => {
                post.has_video = true;
                if let Some(url) = s(m, "thumbnail_url") {
                    post.images.push(Image { url, alt: String::new() });
                }
            }
            _ => {}
        }
    }
    post.quote = t.get("quote").and_then(parse_fx_post).map(Box::new);
    (!post.text.is_empty() || !post.images.is_empty() || post.quote.is_some()).then_some(post)
}

/// X's oEmbed answer: the post's text from its `<blockquote>`, without the trailing
/// "— Name (@handle) date" line.
pub(crate) fn parse_oembed(v: &Value, url: &str) -> Option<Post> {
    let html = s(v, "html")?;
    let p = html.find("<p")?;
    let inner = &html[p..];
    let end = inner.find("</p>").unwrap_or(inner.len());
    let text = super::render::html_to_text(&inner[..end]);
    let text = text.trim().to_string();
    if text.is_empty() {
        return None;
    }
    let handle = s(v, "author_url").and_then(|u| u.rsplit('/').next().map(str::to_string)).filter(|h| !h.is_empty());
    Some(Post { url: url.to_string(), author: s(v, "author_name"), handle, text, ..Default::default() })
}

/// Base URL of the fxtwitter API; tests point it at a mock server.
pub(crate) static FX_API: parking_lot::RwLock<Option<String>> = parking_lot::RwLock::new(None);

pub(crate) fn fx_api_url(id: &str) -> String {
    let base = FX_API.read().clone().unwrap_or_else(|| "https://api.fxtwitter.com".into());
    format!("{}/status/{id}", base.trim_end_matches('/'))
}

pub(crate) fn oembed_url(url: &str) -> String {
    let encoded: String = form_urlencoded::byte_serialize(url.as_bytes()).collect();
    format!("https://publish.twitter.com/oembed?omit_script=1&dnt=true&url={encoded}")
}

/// Downloads the post: fxtwitter first, then oEmbed. Blocks; must not run on the runtime.
pub(crate) fn fetch(rt: &tokio::runtime::Handle, url: &str, id: &str) -> Result<Post, String> {
    let timeout = std::time::Duration::from_secs(20);
    let get = |u: String| -> Result<Value, String> {
        let d = rt.block_on(ln_ai::web::fetch_bytes(&u, API_LIMIT, timeout))?;
        serde_json::from_slice(&d.bytes).map_err(|e| format!("{u}: {e}"))
    };
    let fx = get(fx_api_url(id)).and_then(|v| parse_fx(&v).ok_or_else(|| "fxtwitter: no post".to_string()));
    match fx {
        Ok(p) => Ok(p),
        Err(e) => {
            tracing::warn!("clip: X post {id} via fxtwitter: {e}");
            let canonical = format!("https://x.com/i/status/{id}");
            get(oembed_url(&canonical)).and_then(|v| parse_oembed(&v, url).ok_or_else(|| "oEmbed: no post".to_string())).map_err(|e2| {
                tracing::warn!("clip: X post {id} via oEmbed: {e2}");
                e
            })
        }
    }
}

/// File extension for a downloaded image: from its type, else from the URL (`?format=jpg` or
/// the path), else `jpg`.
pub(crate) fn image_ext(content_type: &str, url: &str) -> String {
    let from_type = match content_type.split(';').next().unwrap_or("").trim() {
        "image/png" => Some("png"),
        "image/jpeg" | "image/jpg" => Some("jpg"),
        "image/gif" => Some("gif"),
        "image/webp" => Some("webp"),
        _ => None,
    };
    if let Some(e) = from_type {
        return e.into();
    }
    let lower = url.to_ascii_lowercase();
    if let Some(f) = lower.split(['?', '&']).find_map(|p| p.strip_prefix("format="))
        && matches!(f, "png" | "jpg" | "jpeg" | "gif" | "webp")
    {
        return f.replace("jpeg", "jpg");
    }
    let path = lower.split(['?', '#']).next().unwrap_or("");
    match path.rsplit_once('.').map(|x| x.1) {
        Some(e @ ("png" | "gif" | "webp")) => e.into(),
        _ => "jpg".into(),
    }
}

/// A short title: "Name: first words of the post".
pub(crate) fn title(p: &Post) -> String {
    let who = p.author.clone().or_else(|| p.handle.as_ref().map(|h| format!("@{h}"))).unwrap_or_else(|| "X".into());
    let first: String = p.text.split_whitespace().filter(|w| !w.starts_with("https://t.co/")).collect::<Vec<_>>().join(" ");
    if first.is_empty() {
        return who;
    }
    let mut t: String = first.chars().take(70).collect();
    if first.chars().count() > 70 {
        if let Some(i) = t.rfind(' ').filter(|i| *i > 30) {
            t.truncate(i);
        }
        t.push('…');
    }
    format!("{who}: {t}")
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn status_ids() {
        assert_eq!(status_id("https://x.com/jack/status/20").as_deref(), Some("20"));
        assert_eq!(status_id("https://twitter.com/jack/status/20?s=46&t=abc").as_deref(), Some("20"));
        assert_eq!(status_id("https://mobile.twitter.com/jack/status/20/photo/1").as_deref(), Some("20"));
        assert_eq!(status_id("https://www.x.com/i/web/status/1585341984679469056").as_deref(), Some("1585341984679469056"));
        assert_eq!(status_id("https://fxtwitter.com/a/status/7#m").as_deref(), Some("7"));
        assert_eq!(status_id("https://x.com/jack"), None);
        assert_eq!(status_id("https://x.com/jack/status/abc"), None);
        assert_eq!(status_id("https://example.com/a/status/20"), None);
        assert_eq!(status_id("https://notx.com/a/status/20"), None);
    }

    #[test]
    fn fx_answer() {
        let v = json!({"code": 200, "message": "OK", "tweet": {
            "url": "https://x.com/a/status/1", "text": "Hello world", "lang": "en", "created_timestamp": 1666809958,
            "author": {"name": "Ann", "screen_name": "ann"},
            "media": {"all": [
                {"type": "photo", "url": "https://pbs.twimg.com/media/X.jpg?name=orig", "altText": "A cat"},
                {"type": "video", "url": "https://video.twimg.com/v.mp4", "thumbnail_url": "https://pbs.twimg.com/t.jpg"}
            ]},
            "quote": {"url": "https://x.com/b/status/2", "text": "Quoted", "author": {"name": "Bo", "screen_name": "bo"}}
        }});
        let p = parse_fx(&v).unwrap();
        assert_eq!(p.author.as_deref(), Some("Ann"));
        assert_eq!(p.handle.as_deref(), Some("ann"));
        assert_eq!(p.posted, Some(1666809958));
        assert_eq!(p.images.len(), 2);
        assert_eq!(p.images[0].alt, "A cat");
        assert!(p.has_video);
        assert_eq!(p.quote.as_ref().unwrap().text, "Quoted");
        assert!(parse_fx(&json!({"code": 404, "message": "NOT_FOUND"})).is_none());
    }

    #[test]
    fn oembed_answer() {
        let v = json!({"author_name": "Ann", "author_url": "https://twitter.com/ann",
            "html": "<blockquote class=\"twitter-tweet\"><p lang=\"en\" dir=\"ltr\">Hello <a href=\"x\">world</a></p>&mdash; Ann (@ann) <a href=\"y\">Oct 1</a></blockquote>"});
        let p = parse_oembed(&v, "https://x.com/ann/status/1").unwrap();
        assert!(p.text.contains("Hello"), "{}", p.text);
        assert!(!p.text.contains("Oct 1"));
        assert_eq!(p.handle.as_deref(), Some("ann"));
    }

    #[test]
    fn extensions_and_titles() {
        assert_eq!(image_ext("image/png", "https://x/y"), "png");
        assert_eq!(image_ext("", "https://pbs.twimg.com/media/A?format=jpg&name=large"), "jpg");
        assert_eq!(image_ext("application/octet-stream", "https://pbs.twimg.com/media/A.webp"), "webp");
        let p = Post { author: Some("Ann".into()), text: "Short https://t.co/abc".into(), ..Default::default() };
        assert_eq!(title(&p), "Ann: Short");
        let long = Post { author: Some("Ann".into()), text: "word ".repeat(40), ..Default::default() };
        assert!(title(&long).ends_with('…'));
    }
}
