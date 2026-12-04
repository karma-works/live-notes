# Companion-API (Android → Live Notes über Tailscale)

Die Android-App „Live Notes Companion“ nimmt Ton auf, nimmt geteilte Links an und zeigt die
Notizen des Rechners an. Sie schreibt **nur neue Notizen**; bestehende Notizen sind auf dem
Handy schreibgeschützt. Die Verarbeitung (Transkription, Zusammenfassung, Inhalte von X/Twitter
und Webseiten holen) läuft auf dem Rechner, auf dem Live Notes läuft (z. B. ein Minix im
Tailnet). Die API ist eine Erweiterung des lokalen Clip-Endpunkts ([clip-api.md](clip-api.md)):
gleicher Port, gleicher Token, `api` in `/v1/ping` ist ab dieser Version **2**.

## Transport

- Live Notes lauscht weiter nur auf `127.0.0.1:47823`. Ins Tailnet bringt ihn
  `tailscale serve --bg 47823`; das Handy spricht dann `https://<rechner>.<tailnet>.ts.net`
  an (gültiges Zertifikat von Tailscale, nur im eigenen Tailnet erreichbar).
- Der `Host`-Schutz gegen DNS-Rebinding lässt dafür zusätzlich Namen unter `.ts.net` zu.
- Jede Anfrage: `Authorization: Bearer <token>`. Das Handy sendet keinen `Origin`.
- **Koppeln:** Live Notes zeigt unter Einstellungen → Handy (bzw. `live-notes --pair` im
  Terminal) einen QR-Code mit dem Link
  `livenotes://pair?url=<https-Basis-URL, URL-kodiert>&token=<token>`.
  Die Kamera-App des Handys öffnet ihn; die Companion-App speichert beides.

## Einrichten

1. Auf dem Rechner mit Live Notes `ffmpeg` installieren (Tonumwandlung) und Tailscale anmelden.
2. Einmalig `tailscale serve --bg 47823` ausführen (bei anderem Port in den Einstellungen diesen).
   Das gibt nur den lokalen Endpunkt per HTTPS im eigenen Tailnet frei.
3. Einstellungen → Handy → „Handy koppeln“, oder `live-notes --pair` im Terminal (auch per SSH,
   während die App läuft). Der QR-Code enthält Adresse und Token; die Kamera-App öffnet die
   Companion-App, die beides übernimmt. Wird der Token neu erzeugt, muss das Handy neu gekoppelt
   werden.
4. Ein Rechner ohne Fenster und ohne Schlüsselbund kann `live-notes --serve-clip` als Dienst
   laufen lassen; der Token liegt dann in `<data>/clip-token` (nur für den Nutzer lesbar), damit
   er Neustarts übersteht.

## Idempotenz

Jeder Eintrag der Warteschlange auf dem Handy hat eine eigene `id` (UUID, 8–64 Zeichen aus
`[A-Za-z0-9-]`). Der Rechner merkt sich jede `id` dauerhaft (`<data>/companion/items.json`).
Wird derselbe Eintrag erneut gesendet, entsteht keine zweite Notiz: die Antwort beschreibt den
vorhandenen Eintrag.

## Eintragsstatus

```json
{ "id": "…", "status": "pending" | "done" | "error",
  "stage": "queued|transcribing|summarizing|fetching|writing|…",   // nur bei pending
  "progress": 0.42,                                                  // optional, 0…1
  "path": "2026/12/2026-12-04 1012 Teamrunde.md",                    // bei done, relativ
  "title": "Teamrunde",                                              // bei done
  "error": "Keine Sprache erkannt." }                                // bei error, Sprache der App
```

`stage` ist einer von `queued`, `converting` (ffmpeg), `waiting_for_recording` (am Rechner läuft
gerade eine Aufnahme), `transcribing`, `summarizing`, `fetching` (Beitrag oder Seite laden),
`fetching_transcript`, `downloading_audio` (YouTube) und `writing`. Unbekannte Werte zeigt die App
als „Wird verarbeitet“.

Der Rechner behält die letzten 5000 abgeschlossenen Einträge. Ältere `id`s sind danach unbekannt;
das Handy hat solche Einträge längst gelöscht.

### `GET /v1/items/{id}`
`200` mit dem Status oben, `404 {"error":"unknown item"}` wenn der Rechner die `id` nicht kennt
(dann sendet das Handy erneut). Ein Eintrag mit `error` kann erneut gesendet werden: ein neuer
Upload mit derselben `id` ersetzt den Fehler und startet die Verarbeitung neu.

## Ton

### `POST /v1/audio?id=<id>&recorded_at=<RFC 3339>`
- Body: die rohe Audiodatei, `Content-Type` `audio/ogg` (Opus, so nimmt die App auf),
  `audio/mp4`, `audio/aac`, `audio/mpeg` oder `audio/wav`. Höchstens 1 GB.
- `recorded_at`: Beginn der Aufnahme mit Zeitzone; wird `created` der Notiz.
- Antwort `202` mit dem Eintragsstatus (`pending`). Ist die `id` bereits `pending` oder `done`,
  wird der Body nicht gelesen bzw. verworfen und `200` mit dem Status geantwortet.
- Der Rechner wandelt mit `ffmpeg` nach 16 kHz mono, transkribiert wie eine Aufnahme
  (Kanal „Ich“), schreibt eine Aufnahmenotiz `YYYY/MM/YYYY-MM-DD HHMM <Titel>.md` und fasst sie
  zusammen, wenn „Automatische Zusammenfassung“ an ist. Danach wird die Tondatei gelöscht.
- Das Handy löscht seine Tondatei erst, wenn `GET /v1/items/{id}` `done` liefert.

## Teilen

### `POST /v1/share`
```json
{ "id": "…", "url": "https://x.com/…/status/123", "text": "optional", "title": "optional" }
```
- `url` fehlt → die erste http(s)-URL in `text` wird genommen. Gibt es keine, wird `text` als
  eigene Notiz gespeichert (`title` oder die erste Zeile als Titel).
- X/Twitter-Beiträge (`x.com`, `twitter.com`, `mobile.twitter.com`, `/status/<zahl>`): Text,
  Autor, Datum, zitierter Beitrag und **Bilder** (bei Videos das Vorschaubild und ein Link).
  Quelle ist die öffentliche fxtwitter-API, ersatzweise X' oEmbed (nur Text). Die Bilder werden
  heruntergeladen und neben der Notiz in `assets/` gespeichert. Beiträge bekommen keine
  Zusammenfassung. YouTube-Links wie bei der Browser-Erweiterung, sonst wird die Webseite geladen.
- Lässt sich der Inhalt nicht laden (Paywall, X nicht erreichbar), wird trotzdem eine Notiz mit
  dem Link, dem geteilten Text und dem Grund gespeichert; der Eintrag ist dann `done`.
- Die Notiz liegt wie Aufnahmen unter `YYYY/MM/` und erscheint in der App unter „Heute“.
- Antwort `202` mit dem Eintragsstatus, bzw. `200` bei bekannter `id`. `400` bei ungültiger
  Anfrage (Fehlertext für den Nutzer).

## Notizen lesen (nur lesen)

### `GET /v1/notes?q=<suche>&limit=<1–200, Standard 50>`
```json
{ "notes": [ { "path": "2026/12/….md", "title": "…", "created": "2026-12-04T10:12:00+01:00",
               "snippet": "optional, nur bei q" } ] }
```
Ohne `q`: die neuesten Notizen des Notizordners, nach `created` (sonst Änderungszeit)
absteigend. Mit `q`: dieselbe Suche wie in der App.

### `GET /v1/note?path=<relativer Pfad>`
`200 {"path","title","created","content"}` — `content` ist die ganze Markdown-Datei samt
Front Matter. Nur `.md` im Notizordner; `..` und Symlinks nach außen → `400`/`404`.

### `GET /v1/file?path=<relativer Pfad>`
Ein Bild aus dem Notizordner (`png`, `jpg`, `jpeg`, `gif`, `webp`, `svg`, `bmp`) mit passendem
`Content-Type`. Bilder in Notizen stehen als `![alt](assets/<hash>.png)` relativ zur Notiz;
die App löst den Pfad relativ zum Ordner der Notiz auf.

Es gibt **keinen** Endpunkt zum Ändern oder Löschen.

## Fehler

Alle Fehler als `{"error":"…"}`: `400`, `401` (Token), `403` (Host/Origin), `404`, `405`,
`413` (zu groß), `503` (App beendet sich). Das Handy wiederholt bei Netzfehlern, `5xx` und
`404` auf `/v1/items` automatisch; bei `400`/`413` zeigt es den Fehler und wiederholt nicht.
`401` heißt: Token geändert, neu koppeln. Links zwischen Notizen löst die App wie Bilder relativ
zum Ordner der Notiz auf. `/v1/notes` hat kein Blättern; ältere Notizen findet die Suche.
